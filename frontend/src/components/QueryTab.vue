<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue';
import { api } from '../api';
import { addFileTab, app, dialogs, infoOf, runTab, type QueryTab, type RunRequest } from '../store';
import type { CatalogTable } from '../sql/context';
import { fail, prefs, savePref, toast } from '../ui';
import {
  mdiConsoleLine, mdiContentCopy, mdiContentCut, mdiRobotOutline, mdiFileTreeOutline, mdiContentPaste, mdiFormatAlignLeft, mdiMagnify, mdiPlay, mdiPlayOutline, mdiSelectAll, mdiCommentOutline,
} from '@mdi/js';
import { ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuSeparator, ContextMenuTrigger } from 'reka-ui';
import { askAgent, panel, programPath, sendToClient, clientOf } from '../terminal';
import Icon from './Icon.vue';
import AgentDiff from './AgentDiff.vue';
import FindBar from './FindBar.vue';
import ResultPanel from './ResultPanel.vue';
import Splitter from './Splitter.vue';
import SqlEditor from './SqlEditor.vue';

const props = defineProps<{ tab: QueryTab }>();

const editor = ref<InstanceType<typeof SqlEditor>>();
const resultHeight = ref(prefs.resultHeight);
const root = ref<HTMLDivElement>();
const maxHeight = ref(800);

const info = computed(() => infoOf(props.tab.connectionId));
const redis = computed(() => info.value?.type === 'Redis');
const session = computed(() => app.sessions[props.tab.connectionId]);
/** The results area only exists once there is something to show in it. */
const hasResults = computed(() => props.tab.items.length > 0);

/** Where each engine looks for a name written without a schema, unless told otherwise. */
const DEFAULT_SCHEMA: Record<string, string> = { PostgreSQL: 'public', SQLServer: 'dbo', H2: 'public', SQLite: 'main' };

const catalog = computed<CatalogTable[]>(() => {
  const tree = session.value?.tree;
  if (!tree) return [];
  // a server-wide tree holds every database, but a query only reaches the one connected to
  const connected = tree.containers.filter((c) => c.parent && c.parent === info.value?.database);
  const containers = connected.length > 0 ? connected : tree.containers;
  // the tree does not always say which one is in use
  const current = containers.find((c) => c.name === session.value?.current)
    ?? containers.find((c) => c.name.toLowerCase() === DEFAULT_SCHEMA[tree.type])
    ?? (containers.length === 1 ? containers[0] : undefined);
  return containers.flatMap((container) => {
    const at = { schema: container.name, current: container === current };
    const views = container.groups.filter((g) => g.title === 'Views' || g.title === 'Materialized views').flatMap((g) => g.items);
    return [
      ...container.tables.map((t) => ({ ...at, name: t.name, columns: t.columns.map((c) => c.name), view: false })),
      ...views.map((name) => ({ ...at, name, columns: [], view: true })),
    ];
  });
});

const keys = computed<string[]>(() => {
  const loaded = session.value?.redis?.loaded;
  const database = Number(session.value?.current?.slice(2) ?? 0);
  return loaded?.[database]?.keys.map((k) => k.arg) ?? [];
});

function inspect(table: CatalogTable): void {
  dialogs.tableInfo = { connectionId: props.tab.connectionId, container: table.schema, table: table.name };
}

/** A tab behind another one has no height to measure (restored tabs start that way): it measures when it comes to the front. */
function shown(): void {
  const height = root.value?.clientHeight ?? 0;
  if (height > 0) maxHeight.value = Math.max(200, height - 160);
  editor.value?.focus();
}

onMounted(() => void nextTick(shown));
watch(() => app.activeTab, (id) => id === props.tab.id && void nextTick(shown));

function run(request: RunRequest): void {
  void runTab(props.tab, request);
}

function runAll(): void {
  if (editor.value) run(editor.value.request('auto'));
}

function runStatement(): void {
  if (editor.value) run(editor.value.request('statement'));
}

/** The execution plan of the selection, or else of the statement at the caret. */
function explain(): void {
  if (!editor.value || redis.value) return;
  let request = editor.value.request('auto');
  if (request.mode === 'all') request = editor.value.request('statement');
  dialogs.explain = { tabId: props.tab.id, connectionId: props.tab.connectionId, title: props.tab.title, request };
}

function keepAgentText(): void {
  props.tab.agentEdit = null;
  editor.value?.focus();
}

function undoAgentText(): void {
  if (!props.tab.agentEdit) return;
  props.tab.text = props.tab.agentEdit.before;
  props.tab.agentEdit = null;
  void nextTick(() => editor.value?.focus());
}

async function save(saveAs = false): Promise<void> {
  if (props.tab.agentEdit) {
    toast('info', 'Keep or undo first', `${props.tab.agentEdit.client} changed this query.`);
    return;
  }
  try {
    const result = await api.saveFile({ path: props.tab.path ?? undefined, text: props.tab.text, name: props.tab.title, saveAs, connectionId: props.tab.connectionId });
    if (result.cancelled || !result.path) return;
    props.tab.path = result.path;
    props.tab.title = result.name ?? props.tab.title;
    props.tab.savedText = props.tab.text;
    toast('ok', 'File saved', result.path);
  } catch (e) {
    fail('Could not save the file', e);
  }
}

async function openFile(): Promise<void> {
  try {
    const opened = await api.openFile(props.tab.connectionId);
    if (opened.cancelled || !opened.path) return;
    addFileTab(props.tab.connectionId, opened.path, opened.name ?? 'Script', opened.text ?? '');
  } catch (e) {
    fail('Could not open the file', e);
  }
}

async function format(): Promise<void> {
  if (!editor.value || redis.value) return;
  const { text, from, to } = editor.value.selectedOrAll();
  if (text.trim() === '') return;
  try {
    const result = await api.formatSql(props.tab.connectionId, text);
    editor.value.replaceRange(from, to, result.sql);
  } catch (e) {
    fail('Could not format the SQL', e);
  }
}

// ---- the editor's right-click menu ----------------------------------------------------------------------------------

const hasSelection = ref(false);

// ---- find and replace ---------------------------------------------------------------------------------------------

const findOpen = ref(false);
const findBar = ref<InstanceType<typeof FindBar>>();

function openFind(): void {
  if (findOpen.value) findBar.value?.focus();
  else findOpen.value = true;
}

function closeFind(): void {
  findOpen.value = false;
  editor.value?.focus();
}

async function copySelection(cut = false): Promise<void> {
  const text = editor.value?.selectedText() ?? '';
  if (text === '') return;
  try {
    await navigator.clipboard.writeText(text);
    if (cut) editor.value?.deleteSelection();
  } catch (e) {
    fail('Could not copy', e);
  }
  editor.value?.focus();
}

async function paste(): Promise<void> {
  try {
    editor.value?.insert(await api.readClipboardText());
  } catch (e) {
    fail('Could not paste', e);
  }
}

// ---- the terminal ---------------------------------------------------------------------------------------------------

const client = computed(() => (panel.supported ? clientOf(info.value?.type ?? '') : null));
const agentFound = computed(() => panel.supported && !redis.value && !!programPath('claude'));

/** The selection, or else the statement (for Redis the line) the caret is in. */
async function statementText(): Promise<string> {
  if (!editor.value) return '';
  const selected = editor.value.selectedText();
  if (selected.trim() !== '') return selected;
  const { text, caret = 0 } = editor.value.request('statement');
  if (redis.value) return text.slice(text.lastIndexOf('\n', caret - 1) + 1).split('\n')[0];
  return (await api.terminalStatement(props.tab.connectionId, text, caret)).text;
}

async function sendToTerminal(): Promise<void> {
  if (!client.value) return;
  if (!session.value) {
    toast('info', 'Not connected', `Connect to ${info.value?.name ?? 'this connection'} first.`);
    return;
  }
  // as for running it: text an agent changed is looked at first (a client runs commands of its own, not only SQL)
  if (props.tab.agentEdit) {
    toast('info', 'Keep or undo first', `${props.tab.agentEdit.client} changed this query.`);
    return;
  }
  try {
    await sendToClient(props.tab.connectionId, await statementText());
  } catch (e) {
    fail('Could not send to the terminal', e);
  }
}

async function askAboutQuery(): Promise<void> {
  try {
    const text = await statementText();
    if (text.trim() !== '') await askAgent(`About this query in my QueryExe tab "${props.tab.title}" on the connection "${info.value?.name}":\n\n${text}\n`);
  } catch (e) {
    fail('Could not ask the agent', e);
  }
}

function gotoError(from: number, to: number): void {
  editor.value?.select(from, to);
  editor.value?.focus();
}

defineExpose({ sendToTerminal, save, openFile, format, runAll, runStatement, explain });
</script>

<template>
  <div ref="root" class="qtab">
    <ContextMenuRoot @update:open="(open: boolean) => { editor?.keepSelection(open); if (open) hasSelection = editor?.hasSelection() ?? false; }">
      <ContextMenuTrigger as-child>
        <div class="editor" @keydown.ctrl.alt.enter.capture.prevent.stop="sendToTerminal">
          <SqlEditor ref="editor" v-model="tab.text" :engine="info?.type ?? ''" :catalog="catalog" :keys="keys" :font-size="prefs.editorFontSize" :word-wrap="prefs.wordWrap"
            :error-range="tab.errorRange" @run="run" @save="save()" @format="format" @find="openFind" @inspect="inspect" />
          <FindBar v-if="findOpen" ref="findBar" :editor="editor" :text="tab.text" @close="closeFind" />
          <AgentDiff v-if="tab.agentEdit" :before="tab.agentEdit.before" :after="tab.text" :client="tab.agentEdit.client" :font-size="prefs.editorFontSize"
            @keep="keepAgentText" @undo="undoAgentText" />
        </div>
      </ContextMenuTrigger>
      <ContextMenuPortal>
        <ContextMenuContent class="menu" @close-auto-focus.prevent="editor?.focus()">
          <ContextMenuItem class="menu-item" :disabled="tab.running" @select="runAll"><Icon :path="mdiPlay" /> {{ hasSelection ? 'Run selection' : 'Run' }} <span class="shortcut">Ctrl Enter</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" :disabled="tab.running" @select="runStatement"><Icon :path="mdiPlayOutline" /> Run statement <span class="shortcut">Ctrl Shift Enter</span></ContextMenuItem>
          <ContextMenuItem v-if="!redis" class="menu-item" :disabled="tab.running" @select="explain"><Icon :path="mdiFileTreeOutline" /> Explain plan</ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" :disabled="!hasSelection" @select="copySelection(true)"><Icon :path="mdiContentCut" /> Cut <span class="shortcut">Ctrl X</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" :disabled="!hasSelection" @select="copySelection()"><Icon :path="mdiContentCopy" /> Copy <span class="shortcut">Ctrl C</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="paste"><Icon :path="mdiContentPaste" /> Paste <span class="shortcut">Ctrl V</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="editor?.selectEverything()"><Icon :path="mdiSelectAll" /> Select all <span class="shortcut">Ctrl A</span></ContextMenuItem>
          <template v-if="client || agentFound">
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem v-if="client" class="menu-item" @select="sendToTerminal"><Icon :path="mdiConsoleLine" /> Send to terminal <span class="shortcut">Ctrl Alt Enter</span></ContextMenuItem>
            <ContextMenuItem v-if="agentFound" class="menu-item" @select="askAboutQuery"><Icon :path="mdiRobotOutline" /> Ask Claude Code about this</ContextMenuItem>
          </template>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem v-if="!redis" class="menu-item" @select="format"><Icon :path="mdiFormatAlignLeft" /> Format SQL <span class="shortcut">Ctrl Shift F</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="editor?.comment()"><Icon :path="mdiCommentOutline" /> Comment / uncomment <span class="shortcut">Ctrl /</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="openFind"><Icon :path="mdiMagnify" /> Find <span class="shortcut">Ctrl F</span></ContextMenuItem>
        </ContextMenuContent>
      </ContextMenuPortal>
    </ContextMenuRoot>
    <template v-if="hasResults">
      <Splitter v-model="resultHeight" reverse :min="120" :max="maxHeight" @commit="savePref('resultHeight', $event)" />
      <div class="results" :style="{ height: resultHeight + 'px' }">
        <ResultPanel :tab="tab" @goto-error="gotoError" />
      </div>
    </template>
  </div>
</template>

<style scoped>
.qtab { display: flex; flex-direction: column; height: 100%; min-height: 0; }
.editor { flex: 1; min-height: 80px; overflow: hidden; position: relative; }
.results { flex: 0 1 auto; min-height: 0; } /* shrinks in a window too small for the saved height, so its status bar stays in view */
</style>
