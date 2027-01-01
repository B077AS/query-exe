<script setup lang="ts">
import { computed, onMounted } from 'vue';
import { chooseDirectory, chooseProgram, panel, refreshTerminalInfo, resetDirectory, resetProgram } from '../terminal';
import { prefs, savePref } from '../ui';
import Pick from './Pick.vue';

const shellNames = computed(() => panel.shells.map((s) => s.name));
const shell = computed({
  get: () => (panel.shells.find((s) => s.id === prefs.terminalShell) ?? panel.shells[0])?.name ?? '',
  set: (name: string) => savePref('terminalShell', panel.shells.find((s) => s.name === name)?.id ?? ''),
});
const sizes = ['11', '12', '13', '14', '15', '16', '18'];
const size = computed({ get: () => String(prefs.terminalFontSize), set: (v: string) => savePref('terminalFontSize', Number(v)) });

const used: Record<string, string> = {
  psql: 'PostgreSQL', mysql: 'MySQL', mariadb: 'MariaDB', sqlcmd: 'SQL Server', sqlite3: 'SQLite', 'redis-cli': 'Redis', ssh: 'SSH shells', claude: 'Claude Code',
};
const clients = computed(() => panel.programs.filter((p) => p.name !== 'claude'));
const agent = computed(() => panel.programs.filter((p) => p.name === 'claude'));
const groups = computed(() => [
  { title: 'Programs', hint: 'Database passwords are handed to these only, never shown on their command line.', items: clients.value },
  { title: 'Agent', hint: 'Gets the QueryExe tools, with the access you set under AI agents. Never gets database passwords.', items: agent.value },
]);

// a program installed since the start shows up
onMounted(() => void refreshTerminalInfo());
</script>

<template>
  <div v-if="!panel.supported" class="hint">Terminals are not available on this system.</div>
  <template v-else>
    <div class="rows">
      <div class="row"><span>Default shell</span><Pick v-model="shell" class="control" :options="shellNames" /></div>
      <div class="row"><span>Text size</span><Pick v-model="size" class="control" :options="sizes" /></div>
      <div class="row">
        <span>New shells start in</span>
        <span class="path selectable" :title="panel.directory ?? undefined">{{ panel.directory ?? 'Your home folder' }}</span>
        <button class="btn sm" @click="chooseDirectory">Choose…</button>
        <button v-if="panel.directory" class="btn sm" @click="resetDirectory">Reset</button>
      </div>
    </div>
    <template v-for="g in groups" :key="g.title">
      <div class="label">{{ g.title }}</div>
      <div class="rows">
        <div v-for="p in g.items" :key="p.name" class="row">
          <span class="what"><b>{{ p.name }}</b><small>{{ used[p.name] }}</small></span>
          <span class="path selectable" :class="{ none: !p.path }" :title="p.path ?? undefined">{{ p.path ?? 'Not found' }}</span>
          <button class="btn sm" @click="chooseProgram(p.name)">Choose…</button>
          <button v-if="p.chosen" class="btn sm" @click="resetProgram(p.name)">Reset</button>
        </div>
      </div>
      <div class="hint">{{ g.hint }}</div>
    </template>
  </template>
</template>

<style scoped>
.rows { border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--bg-raised); }
.row { display: flex; align-items: center; gap: 10px; min-height: 40px; padding: 4px 14px; }
.row + .row { border-top: 1px solid var(--border); }
.row > :first-child { width: 150px; flex: none; }
.control { width: 260px; margin-left: auto; }
.what { display: flex; flex-direction: column; }
.what b { font: 600 12px var(--mono); }
.what small { color: var(--text-3); font-size: 11.5px; }
.path { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text-2); font-size: 12px; direction: ltr; }
.path.none { color: var(--warn); }
.label { margin: 20px 0 8px; }
.hint { margin-top: 6px; color: var(--text-3); font-size: 12px; }
</style>
