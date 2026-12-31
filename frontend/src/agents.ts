import { reactive, watch } from 'vue';
import { api, events, type AgentRequest, type GridPatch, type GridSnapshot } from './api';
import {
  activeTab, app, applyPatch, countAgents, dialogs, infoOf, newTab, setAgentResult, showAgentProgress, type QueryTab,
} from './store';
import { confirmState, errorText, fail, toast, txAsk } from './ui';

// What AI agents do in this window. Java asks, the page does it and answers: the tabs live here, and only the person in front of
// the window can allow a change. Nothing an agent does takes the keyboard from someone who is typing.

/** A statement an agent wants to run, waiting for the user's answer. */
export interface AgentQuestion {
  id: number;
  client: string;
  connection: string;
  connectionId: string;
  schema?: string;
  sql: string;
  summary: string;
  drastic: boolean;
  answer: (answer: 'run' | 'reject' | 'tab') => void;
}

export const agentState = reactive({ question: null as AgentQuestion | null });

const TYPING_MS = 3000;
let lastInput = 0;
for (const type of ['keydown', 'mousedown']) window.addEventListener(type, () => (lastInput = Date.now()), true);

const typing = (): boolean => Date.now() - lastInput < TYPING_MS;
const modal = (): boolean => confirmState.open || txAsk.open || !!agentState.question
  || Object.entries(dialogs).some(([key, value]) => key !== 'settingsSection' && !!value);
/** The user is typing in this tab: its text and results are not to change under their hands. */
const workingIn = (tab: QueryTab): boolean => tab.id === app.activeTab && typing();

function show(tab: QueryTab): boolean {
  if (app.activeTab !== tab.id) {
    if (typing() || modal()) return false;
    app.activeTab = tab.id;
    app.selected = tab.connectionId;
  }
  return true;
}

function tabOf(id: unknown): QueryTab {
  const tab = app.tabs.find((t) => t.id === id);
  if (!tab) throw new Error('That tab was closed.');
  return tab;
}

const grids = (tab: QueryTab): GridSnapshot[] => tab.items.flatMap((i) => (i.kind === 'grid' ? [i.grid] : []));

/** A new tab that leaves the user where they are when they are busy. */
function open(connectionId: string, sql: string, title: string): QueryTab {
  const stay = typing() || modal();
  const { activeTab: front, selected, focused } = app;
  const tab = newTab(connectionId, sql, title);
  tab.agent = true;
  if (stay && front) Object.assign(app, { activeTab: front, selected, focused });
  return tab;
}

function userIsBusy(): never {
  throw new Error('The user is working in that tab right now. Try again in a few seconds.');
}

type Args = Record<string, any>;

const actions: Record<string, (args: Args, id: number) => unknown> = {
  tabs: () => ({
    tabs: app.tabs.map((t) => ({ id: t.id, connectionId: t.connectionId, title: t.title, front: t.id === app.activeTab, hasResult: grids(t).length > 0 })),
  }),

  tab: ({ tab: id }) => {
    const tab = app.tabs.find((t) => t.id === id);
    if (!tab) return {};
    const item = tab.items[tab.active];
    return {
      connectionId: tab.connectionId,
      title: tab.title,
      text: tab.text,
      gridId: item?.kind === 'grid' ? item.grid.id : grids(tab).at(-1)?.id,
      gridIds: grids(tab).map((g) => g.id),
      running: tab.running,
      busy: workingIn(tab),
    };
  },

  open: ({ connectionId, sql, title, client }) => {
    if (!infoOf(connectionId)) throw new Error('That connection no longer exists.');
    const tab = open(connectionId, sql, title || 'From agent');
    toast('info', `${client} opened a query`, 'Read it before you run it.');
    return { tab: tab.id };
  },

  show: ({ tab }) => ({ shown: show(tabOf(tab)) }),

  edit: ({ tab: id, sql, client }) => {
    const tab = tabOf(id);
    if (workingIn(tab)) userIsBusy();
    if (sql !== tab.text) {
      const before = tab.agentEdit?.before ?? tab.text;
      tab.agentEdit = sql === before ? null : { before, client };
      tab.text = sql;
      tab.errorRange = null;
    }
    tab.agent = true;
    show(tab);
    return {};
  },

  result: ({ tab: id, sql, grid, client }) => {
    const tab = tabOf(id);
    if (tab.running) throw new Error('The tab is running something.');
    setAgentResult(tab, sql, grid as GridSnapshot);
    tab.agent = true;
    if (!show(tab)) toast('info', `${client} ran a tab`, `The result is in "${tab.title}".`);
    return {};
  },

  patch: ({ tab: id, gridId, rows, pending, client }) => {
    const tab = tabOf(id);
    if (workingIn(tab)) userIsBusy();
    const index = tab.items.findIndex((i) => i.kind === 'grid' && i.grid.id === gridId);
    const item = tab.items[index];
    if (item?.kind !== 'grid') throw new Error('That result is gone.');
    applyPatch(item.grid, { rows, removed: [], pending, focusRow: 0 } as GridPatch);
    item.grid.agent = { client, mixed: false };
    tab.active = index;
    tab.agent = true;
    if (!show(tab)) toast('info', `${client} changed values`, `Look at "${tab.title}": nothing is saved until you apply.`);
    return {};
  },

  confirm: (args, id) => new Promise((resolve) => {
    agentState.question = {
      ...(args as Omit<AgentQuestion, 'id' | 'answer'>),
      id,
      answer: (answer) => {
        if (agentState.question?.id !== id) return;
        agentState.question = null;
        if (answer === 'tab') {
          // asked to look first: this time the tab comes to the front, the user asked for it
          newTab(args.connectionId, args.sql, `From ${args.client}`).agent = true;
        }
        resolve({ answer });
      },
    };
  }),
};

async function handle(request: AgentRequest): Promise<void> {
  let result: unknown;
  let error: string | undefined;
  try {
    const action = actions[request.action];
    if (!action) throw new Error('Unknown request: ' + request.action);
    result = await action(request.args, request.id);
  } catch (e) {
    error = errorText(e);
  }
  try {
    await api.agentReply(request.id, result, error);
  } catch (e) {
    fail('Could not answer the agent', e);
  }
}

async function serve(): Promise<void> {
  try {
    const { requests } = await api.agentTakeRequests();
    for (const request of requests) void handle(request);
  } catch (e) {
    fail('Could not do what the agent asked', e);
  }
}

/** Call once the tabs are restored: from here on agents can work in them. */
export function initAgents(): void {
  events.onAgentRequest(() => void serve());
  events.onAgentCancel(({ id }) => {
    if (agentState.question?.id === id) agentState.question = null;
  });
  events.onAgentsChanged(() => void countAgents());
  events.onAgentProgress(showAgentProgress);
  // a change the user keeps typing over is theirs from then on
  watch(() => activeTab()?.agentEdit, (edit) => edit && (document.activeElement as HTMLElement | null)?.blur());
  void countAgents();
  // a new or removed connection changes what there is to share
  watch(() => app.connections.map((c) => c.id + c.type).join(), () => void countAgents());
  void serve(); // an agent may have asked for something while the page was loading
}
