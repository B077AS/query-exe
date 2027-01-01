<script setup lang="ts">
import { agentState } from '../agents';
import {
  mdiCheck, mdiClose, mdiConsole, mdiCogOutline, mdiContentSaveOutline, mdiFolderOpenOutline, mdiFileTreeOutline, mdiFormatAlignLeft, mdiLoading, mdiPowerPlugOutline, mdiPlay, mdiPlayOutline,
  mdiPlus, mdiRobotOutline, mdiStop, mdiUndo,
} from '@mdi/js';
import { DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuTrigger } from 'reka-ui';
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { app, activeTab, cancelTab, closeTab, connect, dialogs, finishTx, infoOf, isDirty, newQuery, newTab, setTxMode, settleTransactions, type QueryTab } from '../store';
import { accentByKey } from '../accents';
import { panel, togglePanel } from '../terminal';
import { scheme } from '../theme';
import { confirm, engineBadge, prefs, savePref, shortName } from '../ui';
import ConnectionsTree from './ConnectionsTree.vue';
import EmptyMain from './EmptyMain.vue';
import Icon from './Icon.vue';
import Seg from './Seg.vue';
import QueryTabView from './QueryTab.vue';
import Splitter from './Splitter.vue';
import TerminalPanel from './TerminalPanel.vue';
import Toasts from './Toasts.vue';

const views = ref<Record<string, InstanceType<typeof QueryTabView>>>({});
const width = ref(prefs.treeWidth);
const current = computed(() => activeTab());
const openSessions = computed(() => Object.values(app.sessions));
const view = (): InstanceType<typeof QueryTabView> | undefined => (current.value ? views.value[current.value.id] : undefined);
/** Where the tab in front runs, for the status line. */
const where = computed(() => {
  const info = current.value ? infoOf(current.value.connectionId) : undefined;
  if (!info) return null;
  const session = app.sessions[info.id];
  return { name: info.name, engine: info.type, open: !!session, database: session?.current ?? '' };
});
/** The connection of the tab in front when it is not open (a restored tab, or after a disconnect). */
const redis = computed(() => !!current.value && infoOf(current.value.connectionId)?.type === 'Redis');
const closed = computed(() => {
  const info = current.value ? infoOf(current.value.connectionId) : undefined;
  return info && !app.sessions[info.id] ? info : null;
});

/** How each tab shows its connection: the name, in the colour of its folder (the accent colour without one). */
const tabConnections = computed(() => Object.fromEntries(app.tabs.map((tab) => {
  const info = infoOf(tab.connectionId);
  const color = info?.folder ? app.folderColors[info.folder] : undefined;
  const style: Record<string, string> = color ? { '--conn': accentByKey(color)[scheme.value === 'dark' ? 'dark' : 'light'] } : {};
  return [tab.id, { label: info ? shortName(info.name) : 'deleted', open: !!app.sessions[tab.connectionId], style }];
})));

/** Everything the short label leaves out, as the tab's tooltip. */
function tabTip(tab: QueryTab): string {
  const info = infoOf(tab.connectionId);
  const connection = info
    ? [`${info.name} (${info.type})${app.sessions[info.id] ? '' : ', not connected'}`, info.target]
    : ['The connection of this tab was deleted'];
  return [tab.title, ...connection, tab.path].filter(Boolean).join('\n');
}

async function close(tab: QueryTab): Promise<void> {
  if (isDirty(tab) && !(await confirm('Close without saving?', `"${tab.title}" has changes that are not saved.`, 'Close', true))) return;
  if (!(await settleTransactions([tab], `Close "${tab.title}"?`, 'close'))) return;
  closeTab(tab.id);
}

function onMiddle(event: MouseEvent, tab: QueryTab): void {
  if (event.button === 1) {
    event.preventDefault();
    void close(tab);
  }
}

/** The agent whose changed values still wait for Apply, if any. */
const agentWaiting = computed(() => app.tabs.flatMap((t) => t.items)
  .map((i) => (i.kind === 'grid' && i.grid.agent && i.grid.pending.updates > 0 ? i.grid.agent.client : ''))
  .find((client) => client !== ''));
/** What an agent does now or did a moment ago, else who is connected. */
const AGENT_STEPS: Record<string, [string, string]> = {
  list_connections: ['is looking at the connections', 'looked at the connections'],
  list_schemas: ['is looking at the schemas', 'looked at the schemas'],
  list_tables: ['is looking at the tables', 'looked at the tables'],
  describe_table: ['is reading a table', 'read a table'],
  run_query: ['is running a query', 'ran a query'],
  explain: ['is asking for a query plan', 'asked for a query plan'],
  open_in_editor: ['is opening a query', 'opened a query'],
  list_tabs: ['is looking at your tabs', 'looked at your tabs'],
  read_tab: ['is reading a tab', 'read a tab'],
  edit_tab: ['is editing a query', 'edited a query'],
  show_tab: ['is switching tabs', 'switched tabs'],
  run_tab: ['is running a tab', 'ran a tab'],
  read_result: ['is reading a result', 'read a result'],
  edit_result: ['is changing values', 'changed values'],
  run_statement: ['is preparing a statement', 'ran a statement'],
};
const agentFailed = computed(() => !!app.agentStep && !app.agentStep.running && app.agentStep.outcome !== 'ok');
const agentLine = computed(() => {
  if (agentState.question) return `${agentState.question.client} is waiting for your answer`;
  const step = app.agentStep;
  if ((!step || !step.running) && agentWaiting.value) return `${agentWaiting.value}'s changes wait for you to apply or revert them`;
  if (!step) return app.agentNames.length ? `${app.agentNames.join(', ')} connected` : '';
  const [doing, done] = AGENT_STEPS[step.tool] ?? ['is working', 'did something'];
  const where = step.connection ? ` on ${step.connection}` : '';
  if (step.running) return `${step.client} ${doing}${where}…`;
  return step.outcome === 'ok' ? `${step.client} ${done}${where}` : `${step.client}: that did not work${where}`;
});

function showAgents(): void {
  dialogs.settingsSection = 'agents';
  dialogs.settings = true;
}

function onKey(event: KeyboardEvent): void {
  if (event.ctrlKey && event.code === 'Backquote') {
    event.preventDefault();
    togglePanel();
    return;
  }
  // in a terminal, Ctrl+W, Ctrl+T and the others belong to the program that runs there
  if ((event.target as HTMLElement).closest?.('.term')) return;
  if (!(event.ctrlKey || event.metaKey) || dialogs.connection || dialogs.settings || dialogs.agentAccess || dialogs.tableEditor || dialogs.value) return;
  const key = event.key.toLowerCase();
  if (key === 't' && !event.shiftKey) {
    newQuery();
  } else if (key === 'w') {
    if (current.value) void close(current.value);
  } else if (key === 'o' && !event.shiftKey) {
    void view()?.openFile();
  } else if (key === 's' && event.shiftKey) {
    void view()?.save(true);
  } else if (key === ',') {
    dialogs.settings = true;
  } else if (key === 'tab' && app.tabs.length > 0) {
    const i = app.tabs.findIndex((t) => t.id === app.activeTab);
    app.activeTab = app.tabs[(i + (event.shiftKey ? -1 : 1) + app.tabs.length) % app.tabs.length].id;
  } else {
    return;
  }
  event.preventDefault();
}

onMounted(() => window.addEventListener('keydown', onKey));
onBeforeUnmount(() => window.removeEventListener('keydown', onKey));
</script>

<template>
  <div class="ws">
    <aside class="side" :style="{ width: width + 'px' }">
      <ConnectionsTree />
    </aside>
    <Splitter v-model="width" vertical :min="220" :max="560" @commit="savePref('treeWidth', $event)" />

    <section class="main">
      <div class="tools">
        <button class="btn" :disabled="!current || current.running" title="Run (Ctrl+Enter)" @click="view()?.runAll()">
          <Icon :path="current?.running ? mdiLoading : mdiPlay" class="play" :class="{ spin: current?.running }" />Run <span class="kbd">Ctrl ↵</span>
        </button>
        <button class="btn more" :disabled="!current || current.running" title="Run statement (Ctrl+Shift+Enter)" @click="view()?.runStatement()"><Icon :path="mdiPlayOutline" class="play" /><span class="lbl">Run statement</span> <span class="kbd">Ctrl ⇧ ↵</span></button>
        <button class="btn more" :disabled="!current || !current.running" title="Stop" @click="current && cancelTab(current)"><Icon :path="mdiStop" /><span class="lbl">Stop</span></button>
        <i v-if="!redis" class="vsep" />
        <Seg v-if="!redis" :model-value="current?.tx.manual ? 'manual' : 'auto'" :disabled="!current || current.running" :options="[{ value: 'auto', label: 'Auto-commit' }, { value: 'manual', label: 'Manual' }]"
          @update:model-value="current && setTxMode(current, $event === 'manual')" />
        <template v-if="current?.tx.manual">
          <button class="ib commit" :class="{ on: current.tx.pending > 0 }" :disabled="current.running || current.tx.pending === 0"
            :title="current.tx.pending > 0 ? `Commit ${current.tx.pending} statement${current.tx.pending === 1 ? '' : 's'}: make them permanent` : 'Commit (nothing is waiting)'" @click="finishTx(current, true)">
            <Icon :path="mdiCheck" /><span v-if="current.tx.pending > 0" class="cnt">{{ current.tx.pending }}</span>
          </button>
          <button class="ib" :disabled="current.running || current.tx.pending === 0" :title="current.tx.pending > 0 ? 'Roll back: undo the changes that are not committed' : 'Roll back (nothing is waiting)'" @click="finishTx(current, false)"><Icon :path="mdiUndo" /></button>
        </template>
        <span class="sp" />
        <button v-if="closed" class="connect" :disabled="app.connecting[closed.id]" :title="`Connect to ${closed.name}`" @click="connect(closed)">
          <Icon :path="app.connecting[closed.id] ? mdiLoading : mdiPowerPlugOutline" :class="{ spin: app.connecting[closed.id] }" />{{ app.connecting[closed.id] ? 'Connecting' : 'Connect' }}
        </button>
        <i v-if="closed" class="vsep" />
        <button class="ib" title="Open file (Ctrl+O)" :disabled="!current" @click="view()?.openFile()"><Icon :path="mdiFolderOpenOutline" /></button>
        <button class="ib" title="Save (Ctrl+S)" :disabled="!current" @click="view()?.save()"><Icon :path="mdiContentSaveOutline" /></button>
        <i v-if="!redis" class="vsep" />
        <button v-if="!redis" class="ib" title="Format SQL (Ctrl+Shift+F)" :disabled="!current" @click="view()?.format()"><Icon :path="mdiFormatAlignLeft" /></button>
        <button v-if="!redis" class="ib" title="Explain: show how the statement would run" :disabled="!current || current.running" @click="view()?.explain()"><Icon :path="mdiFileTreeOutline" /></button>
        <i class="vsep" />
        <button v-if="panel.supported" class="ib" :class="{ on: panel.open }" title="Terminal (Ctrl+`)" @click="togglePanel"><Icon :path="mdiConsole" /></button>
        <button class="ib" title="Settings (Ctrl+,)" @click="dialogs.settings = true"><Icon :path="mdiCogOutline" /></button>
      </div>

      <div v-if="app.tabs.length > 0" class="tabs" :class="{ 'no-strip': !prefs.tabStrip }" role="tablist">
        <div v-for="tab in app.tabs" :key="tab.id" class="tab" :class="{ on: tab.id === app.activeTab, off: !tabConnections[tab.id].open }" :style="tabConnections[tab.id].style" role="tab" :title="tabTip(tab)"
          @mousedown="app.activeTab = tab.id; onMiddle($event, tab)">
          <span class="conn">{{ tabConnections[tab.id].label }}</span>
          <Icon v-if="tab.agent" :path="mdiRobotOutline" :size="13" class="robot" title="An agent worked in this tab" />
          <span class="title">{{ tab.title }}</span>
          <span v-if="tab.tx.pending > 0" class="txdot" title="Changes waiting for a commit" />
          <button class="x" title="Close (Ctrl+W)" @mousedown.stop @click.stop="close(tab)"><Icon :path="mdiClose" :size="14" /></button>
        </div>
        <!-- with several connections open, the + asks which one the new query is for -->
        <DropdownMenuRoot v-if="openSessions.length > 1">
          <DropdownMenuTrigger class="ib add" title="New query (Ctrl+T)"><Icon :path="mdiPlus" /></DropdownMenuTrigger>
          <DropdownMenuPortal>
            <DropdownMenuContent class="menu flat" align="start" :side-offset="4">
              <div class="menu-label">New query on</div>
              <DropdownMenuItem v-for="s in openSessions" :key="s.connectionId" class="menu-item" :class="{ on: current?.connectionId === s.connectionId }" @select="newTab(s.connectionId)">
                <span class="badge">{{ engineBadge(s.info.type) }}</span>{{ s.info.name }}
              </DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenuPortal>
        </DropdownMenuRoot>
        <button v-else class="ib add" title="New query (Ctrl+T)" @click="newQuery()"><Icon :path="mdiPlus" /></button>
      </div>

      <!-- the only place .sql files can be dropped (Jolt reports this zone with the files); the toolbar, tabs and tree are outside it -->
      <div v-show="!(panel.open && panel.maximized)" class="views" data-jolt-drop="scripts">
        <EmptyMain v-if="app.tabs.length === 0" />
        <QueryTabView v-for="tab in app.tabs" v-show="tab.id === app.activeTab" :key="tab.id" :ref="(el) => { if (el) views[tab.id] = el as InstanceType<typeof QueryTabView>; }" :tab="tab" />
        <Toasts />
      </div>

      <TerminalPanel />

      <footer v-if="(current && where) || agentLine" class="status" :style="current ? tabConnections[current.id]?.style : undefined">
        <button v-if="agentLine" class="agent" :class="{ busy: app.agentStep?.running, bad: agentFailed, asking: !!agentState.question || !!agentWaiting }" title="AI agents (MCP)" @click="showAgents">
          <Icon :path="mdiRobotOutline" :size="14" /><span class="name" role="status">{{ agentLine }}</span>
        </button>
        <template v-if="current && where">
          <i class="dot" :class="{ off: !where.open }" />
          <span class="name">{{ where.name }}</span>
          <template v-if="!where.open"><i class="vsep" /><span>Not connected</span></template>
          <template v-else-if="where.database"><i class="vsep" /><span class="name">{{ where.database }}</span></template>
          <i class="vsep" /><span>{{ where.engine }}</span>
        </template>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.ws { display: flex; height: 100%; min-height: 0; }
.status { display: flex; align-items: center; justify-content: flex-end; height: 22px; padding: 0 10px; flex: none; background: var(--bg-side); border-top: 1px solid var(--border); font-size: 11.5px; color: var(--text-2); white-space: nowrap; }
.status .name { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.status .vsep { height: 11px; }
.status .agent { display: flex; align-items: center; gap: 6px; min-width: 0; margin-right: auto; padding: 0 4px; border-radius: var(--radius); color: var(--text-2); font-size: inherit; }
.status .agent:hover { background: var(--bg-hover); color: var(--text); }
.status .agent.busy { color: var(--text); }
.status .agent.busy .icon { color: var(--ok); animation: agent-pulse 1.2s ease-in-out infinite; }
.status .agent.bad .icon { color: var(--danger); }
.status .agent.asking, .status .agent.asking .icon { color: var(--warn); }
.tab .robot { flex: none; color: var(--ok); }
@keyframes agent-pulse { 50% { opacity: 0.35; } }
@media (prefers-reduced-motion: reduce) { .status .agent.busy .icon { animation: none; } }
.dot { width: 7px; height: 7px; margin-right: 7px; border-radius: 50%; background: var(--conn, var(--accent)); flex: none; }
.dot.off { background: transparent; border: 1.5px solid var(--text-3); }
.side { flex: none; background: var(--bg-side); display: flex; flex-direction: column; min-height: 0; min-width: 0; }
.main { flex: 1; min-width: 0; display: flex; flex-direction: column; }
/* nothing is squeezed: the bar's own width (not the window's) decides what gets shorter, as the tree beside it can be dragged wide */
.tools { display: flex; align-items: center; gap: 6px; padding: 6px 10px; border-bottom: 1px solid var(--border); background: var(--bg); flex: none; container-type: inline-size; }
.tools > * { flex: none; }
.tools > .sp { flex: 1; }
.tools .play { color: var(--ok); }
.tools .vsep { height: 16px; margin: 0 2px; }
.connect { display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px; border-radius: var(--radius); color: var(--text-2); }
.connect:hover:not(:disabled) { background: var(--bg-hover); color: var(--text); }
.connect:disabled { opacity: 0.6; cursor: default; }
@container (max-width: 940px) {
  .tools .kbd { display: none; }
}
@container (max-width: 780px) {
  .tools .btn.more { width: 28px; padding: 0; }
  .tools .btn.more .lbl { display: none; }
}
.tabs { display: flex; align-items: stretch; background: var(--bg-side); border-bottom: 1px solid var(--border); height: 34px; overflow-x: auto; overflow-y: hidden; flex: none; }
.tab { display: flex; align-items: center; gap: 8px; padding: 0 8px 0 12px; border-right: 1px solid var(--border); color: var(--text-2); position: relative; flex: none; max-width: 360px; --conn: var(--accent); }
.tab:hover { color: var(--text); }
.tab.on { background: var(--bg); color: var(--text); }
.ib.commit.on { width: auto; padding: 0 7px; gap: 4px; grid-auto-flow: column; background: var(--accent-tint-strong); color: var(--accent); }
.ib.commit .cnt { font: 600 12px var(--mono); }
.txdot { width: 7px; height: 7px; border-radius: 50%; background: var(--warn); flex: none; }
.tabs.no-strip .tab.on::after { display: none; }
.tab.on::after { content: ''; position: absolute; left: 0; right: 0; top: 0; height: 2px; background: var(--conn); }
.conn { font: 600 10.5px var(--mono); padding: 1px 5px; border-radius: 3px; background: color-mix(in srgb, var(--conn) 18%, var(--bg)); color: var(--conn); white-space: nowrap; flex: none; }
.tab.off .conn { background: var(--bg-hover); color: var(--text-3); }
.title { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.x { width: 20px; height: 20px; display: grid; place-items: center; border-radius: var(--radius); color: var(--text-3); }
.x:hover { background: var(--bg-hover); color: var(--text); }
.add { align-self: center; margin: 0 4px; flex: none; }
.menu-item .badge { font: 700 9.5px var(--mono); padding: 1px 4px; border-radius: 3px; background: var(--accent-tint-strong); color: var(--accent); }
.views { flex: 1; min-height: 120px; position: relative; }
.views > * { position: absolute; inset: 0; }
/* the notifications sit in the top corner of the code area, clear of the toolbar and the tabs */
.views > .toasts { inset: 12px 16px auto auto; }
/* while files are dragged over the drop area: a frame on all four edges and a faint tint, drawn inside the area's own box so
   nothing is clipped and the editor stays readable underneath */
.views::before, .views::after { content: ''; position: absolute; inset: 0; z-index: 5; pointer-events: none; opacity: 0; }
.views::before { background: var(--accent); }
.views::after { border: 2px solid var(--accent); }
.views[data-jolt-drop-over]::before { opacity: 0.08; }
.views[data-jolt-drop-over]::after { opacity: 1; }
</style>
