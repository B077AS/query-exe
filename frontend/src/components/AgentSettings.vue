<script setup lang="ts">
import { mdiCheck, mdiChevronDown, mdiChevronRight, mdiContentCopy, mdiInformationOutline, mdiRobotOutline } from '@mdi/js';
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { api, events, type AgentAccess, type AgentStatus, type AgentTool } from '../api';
import { fail, toast } from '../ui';
import AgentActivity from './AgentActivity.vue';
import Icon from './Icon.vue';
import Seg from './Seg.vue';

const status = ref<AgentStatus | null>(null);

async function load(request: () => Promise<AgentStatus> = api.agentStatus): Promise<void> {
  try {
    status.value = await request();
  } catch (e) {
    fail('Could not read the agent settings', e);
  }
}

const tools = ref<AgentTool[] | null>(null);
const busy = ref('');
const byHand = ref(false);

/** Adding and removing run the tool's own command line, which takes a moment. */
async function changeTools(id: string, request: () => Promise<{ tools: AgentTool[] }>, failed: string): Promise<void> {
  busy.value = id;
  try {
    tools.value = (await request()).tools;
  } catch (e) {
    fail(failed, e);
  } finally {
    busy.value = '';
  }
}
const loadTools = () => changeTools('', api.agentTools, 'Could not look for agent tools');
const addTool = (t: AgentTool) => changeTools(t.id, () => api.agentAddTool(t.id), `Could not add QueryExe to ${t.name}`);
const removeTool = (t: AgentTool) => changeTools(t.id, () => api.agentRemoveTool(t.id), `Could not remove QueryExe from ${t.name}`);

function toolHint(t: AgentTool): string {
  if (t.state === 'outdated') return 'It starts another copy of QueryExe.';
  if (t.state === 'missing') return 'Found on this computer';
  return t.id === 'claude' ? 'New Claude Code sessions can use it.' : 'To remove it, run "MCP: List Servers" in VS Code.';
}

let stop = () => {};
onMounted(() => {
  stop = events.onAgentsChanged(() => void load());
  void load();
  void loadTools();
});
onUnmounted(() => stop());

const toggle = () => load(() => api.agentSetEnabled(!status.value?.enabled));
const setAccess = (id: string, access: AgentAccess) => load(() => api.agentSetAccess(id, access));
const levels = (runsSql: boolean): { value: AgentAccess; label: string }[] => [
  { value: 'off', label: 'Off' },
  { value: 'read', label: 'Read only' },
  ...(runsSql ? [{ value: 'ask' as const, label: 'Ask before changes' }] : []),
];
const showActivity = ref(false);
const problems = computed(() => status.value?.activity.filter((a) => a.outcome !== 'ok').length ?? 0);
const disconnect = () => load(api.agentDisconnect);

// PowerShell reads a bare @ at the start of a word as something else
const quoted = (argument: string): string => (/[\s"]|^@/.test(argument) ? `"${argument.replace(/"/g, '\\"')}"` : argument);
const claudeCommand = computed(() => `claude mcp add --scope user queryexe -- ${(status.value?.command ?? []).map(quoted).join(' ')}`);
const json = computed(() => {
  const [command, ...args] = status.value?.command ?? [''];
  return JSON.stringify({ mcpServers: { queryexe: { command, args } } }, null, 2);
});

async function copy(text: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text);
    toast('ok', 'Copied');
  } catch (e) {
    fail('Could not copy', e);
  }
}

const time = (millis: number): string => new Date(millis).toLocaleTimeString();
</script>

<template>
  <div v-if="status" class="agents">
    <div class="toggle" role="switch" tabindex="0" :aria-checked="status.enabled" @click="toggle" @keydown.space.prevent="toggle" @keydown.enter="toggle">
      <div>
        <div class="title">Let AI agents use QueryExe</div>
        <div class="hint">Agents such as Claude Code can work with the connections you pick below. They change nothing without your OK. What their queries return is sent to whoever provides the agent's model.</div>
      </div>
      <span class="switch" :class="{ on: status.enabled }"><i /></span>
    </div>
    <div v-if="status.problem" class="note"><Icon :path="mdiInformationOutline" /><span>Agents cannot connect: {{ status.problem }}</span></div>

    <template v-if="status.enabled">
      <div class="label">Connected now</div>
      <div v-if="status.clients.length === 0" class="hint">No agent is connected.</div>
      <div v-for="(c, i) in status.clients" :key="i" class="line">
        <Icon :path="mdiRobotOutline" /><span class="name">{{ c.name }}</span><span class="hint">version {{ c.version }}</span><span class="hint">since {{ time(c.since) }}</span>
      </div>
      <button v-if="status.clients.length > 0" class="btn sm" @click="disconnect">Disconnect</button>

      <div class="label">Connections</div>
      <div v-if="status.connections.length === 0" class="hint">You have no saved connections.</div>
      <div v-for="c in status.connections" :key="c.id" class="line connection">
        <span class="name">{{ c.name }}</span>
        <span class="hint">{{ c.type }}{{ c.available && !c.runsSql ? ', structure only: it cannot be held to read-only' : '' }}</span>
        <span class="grow" />
        <Seg v-if="c.available" :model-value="c.access" :options="levels(c.runsSql)" @update:model-value="(v) => setAccess(c.id, v)" />
        <span v-else class="hint">Not available to agents yet</span>
      </div>
      <div class="note">
        <Icon :path="mdiInformationOutline" />
        <span>Read only stops statements that change data. Ask before changes lets an agent propose one, which runs only when you press the button. An account that may run server programs or reach other servers can still do that through functions: for production, connect with an account that can only read.</span>
      </div>

      <div class="label">Add QueryExe to your agent</div>
      <div v-if="status.command.length === 0" class="hint">Restart QueryExe once to finish updating. You can add it here after that.</div>
      <template v-else>
        <div v-for="t in tools ?? []" :key="t.id" class="tool">
          <div class="grow">
            <div class="line"><span class="name">{{ t.name }}</span><span v-if="t.state === 'added'" class="added"><Icon :path="mdiCheck" />Added</span></div>
            <div class="hint">{{ toolHint(t) }}</div>
          </div>
          <button v-if="t.state !== 'added'" class="btn sm primary" :disabled="busy !== ''" @click="addTool(t)">{{ busy === t.id ? 'Adding…' : t.state === 'outdated' ? 'Update' : 'Add' }}</button>
          <button v-else-if="t.removable" class="btn sm" :disabled="busy !== ''" @click="removeTool(t)">{{ busy === t.id ? 'Removing…' : 'Remove' }}</button>
        </div>
        <div v-if="tools?.length === 0" class="hint">Neither Claude Code nor VS Code was found on this computer.</div>
        <button class="byhand" :aria-expanded="byHand" @click="byHand = !byHand"><Icon :path="byHand ? mdiChevronDown : mdiChevronRight" />Show the command</button>
        <template v-if="byHand">
          <div class="hint">For Claude Code, run this once:</div>
          <div class="copy"><pre>{{ claudeCommand }}</pre><button class="ib" title="Copy" @click="copy(claudeCommand)"><Icon :path="mdiContentCopy" /></button></div>
          <div class="hint">For other MCP clients:</div>
          <div class="copy"><pre>{{ json }}</pre><button class="ib" title="Copy" @click="copy(json)"><Icon :path="mdiContentCopy" /></button></div>
        </template>
      </template>

      <div class="label">What agents did</div>
      <div class="summary">
        <div class="grow">
          <div>{{ status.activity.length === 0 ? 'Nothing yet' : `${status.activity.length} ${status.activity.length === 1 ? 'action' : 'actions'} since QueryExe started` }}</div>
          <div class="hint">{{ problems === 0 ? 'The list empties when QueryExe closes.' : `${problems} ${problems === 1 ? 'was' : 'were'} refused or failed` }}</div>
        </div>
        <button class="btn sm" :disabled="status.activity.length === 0" @click="showActivity = true">See all</button>
      </div>
      <AgentActivity v-if="showActivity" :activity="status.activity" @close="showActivity = false" @clear="load(api.agentClearActivity)" />
    </template>
  </div>
</template>

<style scoped>
.agents { display: flex; flex-direction: column; gap: 8px; align-items: stretch; }
.toggle { display: flex; align-items: center; justify-content: space-between; gap: 20px; padding: 14px 16px; border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--bg-raised); cursor: pointer; }
.toggle:hover { border-color: var(--border-strong); }
.title { font-weight: 600; }
.switch { width: 38px; height: 22px; border-radius: 11px; background: var(--border-strong); position: relative; flex: none; }
.switch i { position: absolute; top: 3px; left: 3px; width: 16px; height: 16px; border-radius: 50%; background: #fff; }
.switch.on { background: var(--accent); }
.switch.on i { left: 19px; }
.label { margin-top: 14px; }
.line { display: flex; align-items: center; gap: 10px; min-width: 0; }
.connection { min-height: 32px; }
.name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.grow { flex: 1; }
.agents > .btn { align-self: flex-start; }
.note { display: flex; gap: 10px; align-items: flex-start; padding: 12px 14px; border-radius: var(--radius-lg); background: var(--accent-tint); color: var(--text-2); }
.note .icon { color: var(--accent); margin-top: 1px; flex: none; }
.tool { display: flex; align-items: center; gap: 12px; padding: 10px 14px; border: 1px solid var(--border); border-radius: var(--radius-lg); }
.added { display: inline-flex; align-items: center; gap: 4px; font-size: 12px; color: var(--ok); }
.byhand { display: flex; align-items: center; gap: 6px; align-self: flex-start; padding: 4px 0; color: var(--text-2); }
.byhand:hover { color: var(--text); }
.copy { display: flex; align-items: flex-start; gap: 6px; }
pre { flex: 1; margin: 0; padding: 8px 10px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg); font: 12px/1.5 var(--mono); white-space: pre-wrap; word-break: break-all; user-select: text; }
.summary { display: flex; align-items: center; gap: 16px; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius-lg); }
</style>
