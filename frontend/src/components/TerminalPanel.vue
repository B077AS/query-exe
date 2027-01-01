<script setup lang="ts">
import '@xterm/xterm/css/xterm.css';
import {
  mdiArrowCollapse, mdiArrowExpand, mdiBash, mdiChevronDown, mdiClose, mdiConsole, mdiContentCopy, mdiContentPaste, mdiEraser, mdiPlus,
  mdiPowershell, mdiRobotOutline, mdiSelectAll, mdiSsh,
} from '@mdi/js';
import {
  ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuSeparator, ContextMenuTrigger,
  DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuSeparator, DropdownMenuTrigger,
} from 'reka-ui';
import { computed, nextTick, onBeforeUnmount, ref, watch, type ComponentPublicInstance } from 'vue';
import { accentByKey } from '../accents';
import { app, infoOf } from '../store';
import {
  clearActive, clientOf, closeTerminal, copyActive, fitActive, focusActive, hasSelection, initTerminals, mount, openAgent, openClient,
  openShell, openSsh, panel, pasteActive, programPath, select, selectAllActive, togglePanel, type TerminalTab,
} from '../terminal';
import { scheme } from '../theme';
import { prefs, savePref, shortName } from '../ui';
import Icon from './Icon.vue';
import Splitter from './Splitter.vue';

const height = ref(prefs.terminalHeight);
const root = ref<HTMLElement>();
const maxHeight = ref(600);
const selected = ref(false);

function shellIcon(id: string): string {
  if (id === 'pwsh' || id === 'powershell') return mdiPowershell;
  if (id === 'git-bash' || id === 'bash' || id === 'zsh' || id === 'fish' || id.startsWith('wsl-')) return mdiBash;
  return mdiConsole;
}

const icon = (tab: TerminalTab): string =>
  tab.kind === 'agent' ? mdiRobotOutline : tab.kind === 'ssh' ? mdiSsh : shellIcon(panel.shells.find((s) => s.name === tab.name)?.id ?? '');

/** A connection's name in the colour of its folder, as on the query tabs. */
function badge(connectionId: string): { label: string; style: Record<string, string> } {
  const info = infoOf(connectionId);
  const color = info?.folder ? app.folderColors[info.folder] : undefined;
  const style: Record<string, string> = color ? { '--conn': accentByKey(color)[scheme.value === 'dark' ? 'dark' : 'light'] } : {};
  return { label: info ? shortName(info.name) : 'deleted', style };
}

const badges = computed(() => Object.fromEntries(panel.tabs.filter((t) => t.connectionId).map((t) => [t.key, badge(t.connectionId)])));
const connected = computed(() => Object.values(app.sessions).map((s) => s.info).filter((c) => clientOf(c.type) || c.ssh));

// the element may appear while the panel is still hidden: opened as soon as it can be measured
const screens = new Map<number, HTMLElement>();
const observer = new ResizeObserver((entries) => {
  for (const entry of entries) {
    const key = Number((entry.target as HTMLElement).dataset.key);
    if ((entry.target as HTMLElement).offsetParent) mount(key, entry.target as HTMLElement);
  }
  fitActive();
});
function screen(key: number, element: Element | ComponentPublicInstance | null): void {
  const known = screens.get(key);
  if (element instanceof HTMLElement && known !== element) {
    screens.set(key, element);
    observer.observe(element);
  } else if (!element && known) {
    screens.delete(key);
    observer.unobserve(known);
  }
}

watch(() => panel.open, (open) => {
  if (!open) return;
  const column = root.value?.parentElement?.clientHeight ?? 0;
  if (column > 0) maxHeight.value = Math.max(200, column - 220);
  void nextTick(() => {
    fitActive();
    focusActive();
  });
});

onBeforeUnmount(() => observer.disconnect());
void initTerminals();
</script>

<template>
  <Splitter v-show="panel.open && !panel.maximized" v-model="height" reverse :min="100" :max="maxHeight" @commit="savePref('terminalHeight', $event)" />
  <div v-show="panel.open" ref="root" class="term" :class="{ max: panel.maximized }" :style="panel.maximized ? undefined : { height: height + 'px' }">
    <div class="bar">
      <div class="list" role="tablist">
        <div v-for="tab in panel.tabs" :key="tab.key" class="tt" :class="{ on: tab.key === panel.active, ended: tab.exit !== null }" :style="badges[tab.key]?.style" role="tab"
          :title="tab.connectionId ? `${tab.name} on ${infoOf(tab.connectionId)?.name ?? 'a deleted connection'}` : tab.name"
          @mousedown.left="select(tab.key)" @mousedown.middle.prevent="closeTerminal(tab.key)">
          <span v-if="badges[tab.key]" class="conn">{{ badges[tab.key].label }}</span>
          <Icon v-if="tab.kind !== 'db'" :path="icon(tab)" :size="14" />
          <span>{{ tab.kind === 'ssh' ? 'SSH' : tab.name }}</span>
          <button class="x" title="Close terminal" @mousedown.stop @click.stop="closeTerminal(tab.key)"><Icon :path="mdiClose" :size="13" /></button>
        </div>
      </div>
      <button class="ib" title="New terminal" @click="openShell()"><Icon :path="mdiPlus" /></button>
      <DropdownMenuRoot>
        <DropdownMenuTrigger class="ib narrow" title="Choose what to open"><Icon :path="mdiChevronDown" :size="14" /></DropdownMenuTrigger>
        <DropdownMenuPortal>
          <DropdownMenuContent class="menu flat" align="start" :side-offset="4" @close-auto-focus.prevent="focusActive()">
            <div class="menu-label">Shells</div>
            <DropdownMenuItem v-for="s in panel.shells" :key="s.id" class="menu-item" @select="openShell(s.id)"><Icon :path="shellIcon(s.id)" /> {{ s.name }}</DropdownMenuItem>
            <template v-if="connected.length > 0">
              <DropdownMenuSeparator class="menu-sep" />
              <div class="menu-label">Open connections</div>
              <template v-for="c in connected" :key="c.id">
                <DropdownMenuItem v-if="clientOf(c.type)" class="menu-item" @select="openClient(c.id)">
                  <span class="conn" :style="badge(c.id).style">{{ badge(c.id).label }}</span> {{ clientOf(c.type) }}
                  <span v-if="!programPath(clientOf(c.type)!)" class="shortcut">not found</span>
                </DropdownMenuItem>
                <DropdownMenuItem v-if="c.ssh" class="menu-item" @select="openSsh(c.id)"><span class="conn" :style="badge(c.id).style">{{ badge(c.id).label }}</span> SSH</DropdownMenuItem>
              </template>
            </template>
            <DropdownMenuSeparator class="menu-sep" />
            <div class="menu-label">Agents</div>
            <DropdownMenuItem class="menu-item" :disabled="!programPath('claude')" @select="openAgent()">
              <Icon :path="mdiRobotOutline" /> Claude Code <span v-if="!programPath('claude')" class="shortcut">not found</span>
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenuPortal>
      </DropdownMenuRoot>
      <span class="sp" />
      <button class="ib" :title="panel.maximized ? 'Restore' : 'Maximize'" @click="panel.maximized = !panel.maximized"><Icon :path="panel.maximized ? mdiArrowCollapse : mdiArrowExpand" :size="15" /></button>
      <button class="ib" title="Hide (Ctrl+`)" @click="togglePanel"><Icon :path="mdiClose" /></button>
    </div>
    <ContextMenuRoot @update:open="(open: boolean) => { if (open) selected = hasSelection(); }">
      <ContextMenuTrigger as-child>
        <div class="screens">
          <div v-for="tab in panel.tabs" v-show="tab.key === panel.active" :key="tab.key" :ref="(el) => screen(tab.key, el)" class="screen" :data-key="tab.key" />
        </div>
      </ContextMenuTrigger>
      <ContextMenuPortal>
        <ContextMenuContent class="menu" @close-auto-focus.prevent="focusActive()">
          <ContextMenuItem class="menu-item" :disabled="!selected" @select="copyActive"><Icon :path="mdiContentCopy" /> Copy <span class="shortcut">Ctrl C</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="pasteActive"><Icon :path="mdiContentPaste" /> Paste <span class="shortcut">Ctrl V</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="selectAllActive"><Icon :path="mdiSelectAll" /> Select all</ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" @select="clearActive"><Icon :path="mdiEraser" /> Clear</ContextMenuItem>
        </ContextMenuContent>
      </ContextMenuPortal>
    </ContextMenuRoot>
  </div>
</template>

<style scoped>
.term { flex: 0 1 auto; display: flex; flex-direction: column; min-height: 100px; background: var(--bg); }
.term.max { flex: 1; }
.bar { display: flex; align-items: center; gap: 2px; height: 30px; padding-right: 6px; flex: none; background: var(--bg-side); border-bottom: 1px solid var(--border); }
.list { display: flex; align-self: stretch; min-width: 0; overflow-x: auto; overflow-y: hidden; }
.tt { display: flex; align-items: center; gap: 7px; flex: none; padding: 0 6px 0 11px; border-right: 1px solid var(--border); color: var(--text-2); font-size: 12px; position: relative; --conn: var(--accent); }
.tt:hover { color: var(--text); }
.tt.on { background: var(--bg); color: var(--text); }
.tt.on::after { content: ''; position: absolute; left: 0; right: 0; top: 0; height: 2px; background: var(--conn); }
.tt.ended { color: var(--text-3); }
.conn { font: 600 10.5px var(--mono); padding: 1px 5px; border-radius: 3px; background: color-mix(in srgb, var(--conn, var(--accent)) 18%, var(--bg)); color: var(--conn, var(--accent)); white-space: nowrap; flex: none; }
.x { width: 18px; height: 18px; display: grid; place-items: center; border-radius: var(--radius); color: var(--text-3); }
.x:hover { background: var(--bg-hover); color: var(--text); }
.narrow { width: 18px; }
.sp { flex: 1; }
.screens { flex: 1; min-height: 0; position: relative; }
.screen { position: absolute; inset: 4px 0 0 10px; }
</style>
