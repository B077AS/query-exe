<script setup lang="ts">
import { mdiChevronRight, mdiCogOutline, mdiRobotOutline, mdiTableAccount } from '@mdi/js';
import { ContextMenuItem, ContextMenuPortal, ContextMenuSeparator, ContextMenuSub, ContextMenuSubContent, ContextMenuSubTrigger } from 'reka-ui';
import { computed } from 'vue';
import type { AgentAccess } from '../api';
import { app, dialogs, setAgentAccess } from '../store';
import Icon from './Icon.vue';

// The "Agent access" entry of a connection's right-click menu.
const props = defineProps<{ connectionId: string }>();

const LEVELS: { value: AgentAccess; label: string }[] = [
  { value: 'off', label: 'Off' },
  { value: 'read', label: 'Read only' },
  { value: 'ask', label: 'Ask before changes' },
];

const connection = computed(() => app.agents?.connections.find((c) => c.id === props.connectionId));
/** What the closed entry says, so that looking does not take opening the submenu. */
const now = computed(() => {
  if (!app.agents?.enabled) return '';
  return { off: '', read: 'Read only', ask: 'Ask' }[connection.value?.access ?? 'off'];
});

function turnOn(): void {
  dialogs.settingsSection = 'agents';
  dialogs.settings = true;
}
</script>

<template>
  <ContextMenuItem v-if="connection && !connection.available" class="menu-item" disabled>
    <Icon :path="mdiRobotOutline" /> Agent access <span class="shortcut">not for {{ connection.type }}</span>
  </ContextMenuItem>
  <ContextMenuSub v-else-if="connection">
    <ContextMenuSubTrigger class="menu-item">
      <Icon :path="mdiRobotOutline" /> Agent access <span class="shortcut">{{ now }}</span><Icon :path="mdiChevronRight" />
    </ContextMenuSubTrigger>
    <ContextMenuPortal>
      <ContextMenuSubContent class="menu">
        <template v-if="app.agents?.enabled">
          <ContextMenuItem v-for="l in LEVELS" :key="l.value" class="menu-item" :class="{ on: connection.access === l.value }" :disabled="l.value === 'ask' && !connection.runsSql"
            @select="setAgentAccess(connectionId, l.value)">
            {{ l.label }}<span v-if="l.value === 'ask' && !connection.runsSql" class="shortcut">structure only</span>
          </ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" @select="dialogs.agentAccess = true"><Icon :path="mdiTableAccount" /> All connections…</ContextMenuItem>
        </template>
        <template v-else>
          <div class="menu-label">AI agents are off</div>
          <ContextMenuItem class="menu-item" @select="turnOn"><Icon :path="mdiCogOutline" /> Turn on in Settings…</ContextMenuItem>
        </template>
      </ContextMenuSubContent>
    </ContextMenuPortal>
  </ContextMenuSub>
</template>
