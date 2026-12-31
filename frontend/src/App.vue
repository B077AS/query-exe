<script setup lang="ts">
import { nextTick, onMounted } from 'vue';
import { api } from './api';
import ActiveConnectionsDialog from './components/ActiveConnectionsDialog.vue';
import AgentAccessDialog from './components/AgentAccessDialog.vue';
import DropFilesDialog from './components/DropFilesDialog.vue';
import ColumnInfoDialog from './components/ColumnInfoDialog.vue';
import ConfirmDialog from './components/ConfirmDialog.vue';
import TransactionDialog from './components/TransactionDialog.vue';
import ConnectionDialog from './components/ConnectionDialog.vue';
import DiagramDialog from './components/DiagramDialog.vue';
import MonitorDialog from './components/MonitorDialog.vue';
import FolderDialog from './components/FolderDialog.vue';
import GenerateDialog from './components/GenerateDialog.vue';
import NewContainerDialog from './components/NewContainerDialog.vue';
import PasswordDialog from './components/PasswordDialog.vue';
import PromptDialog from './components/PromptDialog.vue';
import ScriptDialog from './components/ScriptDialog.vue';
import ValueDialog from './components/ValueDialog.vue';
import FieldMenu from './components/FieldMenu.vue';
import ExplainDialog from './components/ExplainDialog.vue';
import SettingsDialog from './components/SettingsDialog.vue';
import TableEditor from './components/TableEditor.vue';
import TableInfoDialog from './components/TableInfoDialog.vue';
import Workspace from './components/Workspace.vue';
import { initUpdates } from './updates';
import { initAgents } from './agents';
import AgentConfirm from './components/AgentConfirm.vue';
import { app, askBeforeClosing, dialogs, initStore, loadConnections, restoreSessions, restoreTabs } from './store';

onMounted(async () => {
  initStore();
  await loadConnections();
  await restoreTabs();
  // an earlier page was here before (a crash, a reload): Java dropped its tabs but kept the connections open
  if (window.__QUERYEXE__?.reloaded) restoreSessions();
  app.ready = true;
  initAgents();
  askBeforeClosing();
  void initUpdates();
  // The content is rendered: now the window may appear. A short timeout rather than requestAnimationFrame, because the window
  // starts hidden and a hidden web view runs no animation frames (the signal never came, so the window only appeared when
  // Java's 10 second fallback timer fired).
  await nextTick();
  setTimeout(() => void api.windowReady().catch(() => undefined), 60);
});
</script>

<template>
  <Workspace v-if="app.ready" />

  <ConnectionDialog v-if="dialogs.connection" :id="dialogs.connection.id" :type="dialogs.connection.type" :folder="dialogs.connection.folder" />
  <PasswordDialog v-if="dialogs.password" />
  <SettingsDialog v-if="dialogs.settings" />
  <AgentAccessDialog v-if="dialogs.agentAccess" />
  <ActiveConnectionsDialog v-if="dialogs.activeConnections" />
  <DropFilesDialog v-if="dialogs.dropFiles" />
  <TableEditor v-if="dialogs.tableEditor" :connection-id="dialogs.tableEditor.connectionId" :container="dialogs.tableEditor.container" :table="dialogs.tableEditor.table" />
  <TableInfoDialog v-if="dialogs.tableInfo" />
  <ColumnInfoDialog v-if="dialogs.columnInfo" />
  <GenerateDialog v-if="dialogs.generate" />
  <DiagramDialog v-if="dialogs.diagram" />
  <MonitorDialog v-if="dialogs.monitor" :key="dialogs.monitor.connectionId" />
  <ScriptDialog v-if="dialogs.script" />
  <ValueDialog v-if="dialogs.value" />
  <ExplainDialog v-if="dialogs.explain" />
  <NewContainerDialog v-if="dialogs.newContainer" />
  <PromptDialog />
  <FolderDialog />
  <ConfirmDialog />
  <TransactionDialog />
  <FieldMenu />
  <AgentConfirm />
</template>
