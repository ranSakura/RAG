<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import { api, clearStoredAuth, getStoredAuth } from './api';
import { errorMessage } from './utils';
import AuthView from './components/AuthView.vue';
import ChatView from './components/ChatView.vue';
import DocumentsView from './components/DocumentsView.vue';
import RetrievalView from './components/RetrievalView.vue';

const TABS = [
  { key: 'documents', label: '文档', icon: '▤' },
  { key: 'retrieval', label: '检索', icon: '⌕' },
  { key: 'chat', label: '问答', icon: '✧' },
];

const auth = ref(getStoredAuth());
const knowledgeBases = ref([]);
const currentKb = ref(null);
const activeTab = ref('documents');
const jumpTarget = ref(null);
const kbLoading = ref(false);
const kbError = ref('');
const sidebarOpen = ref(false);
const createOpen = ref(false);
const creatingKb = ref(false);
const createError = ref('');
const kbForm = reactive({ name: '', description: '', visibility: 'PRIVATE' });

const isAuthenticated = computed(() => Boolean(auth.value?.token));
const currentUserId = computed(() => auth.value?.user?.id ?? null);
const canWriteKb = computed(() => currentKb.value && Number(currentKb.value.ownerId) === Number(currentUserId.value));
const canDeleteKb = computed(() => canWriteKb.value);
const activeTabMeta = computed(() => TABS.find((tab) => tab.key === activeTab.value) || TABS[0]);

function handleAuthExpired() {
  clearStoredAuth();
  auth.value = null;
  knowledgeBases.value = [];
  currentKb.value = null;
  activeTab.value = 'documents';
  jumpTarget.value = null;
}

async function loadKnowledgeBases({ silent = false } = {}) {
  if (!isAuthenticated.value) return;
  if (!silent) kbLoading.value = true;
  kbError.value = '';
  try {
    const result = await api.listKnowledgeBases(1, 100);
    const records = result?.records || [];
    knowledgeBases.value = records;
    const currentId = currentKb.value?.id;
    if (currentId) {
      const refreshed = records.find((item) => item.id === currentId) || null;
      currentKb.value = refreshed;
      if (!refreshed) {
        currentKb.value = null;
        if (records.length) selectKnowledgeBase(records[0]);
      }
    } else if (records.length) {
      selectKnowledgeBase(records[0]);
    }
  } catch (requestError) {
    if (!silent) kbError.value = errorMessage(requestError);
  } finally {
    if (!silent) kbLoading.value = false;
  }
}

function selectKnowledgeBase(kb) {
  const changed = currentKb.value?.id !== kb?.id;
  currentKb.value = kb;
  if (changed) {
    activeTab.value = 'documents';
    jumpTarget.value = null;
    sidebarOpen.value = false;
  }
}

function openCreateKb() {
  kbForm.name = '';
  kbForm.description = '';
  kbForm.visibility = 'PRIVATE';
  createError.value = '';
  createOpen.value = true;
}

function closeCreateKb() {
  if (creatingKb.value) return;
  createOpen.value = false;
}

async function createKnowledgeBase() {
  const name = kbForm.name.trim();
  if (!name) {
    createError.value = '请填写知识库名称';
    return;
  }
  if (name.length > 64) {
    createError.value = '知识库名称不能超过 64 个字符';
    return;
  }
  if (kbForm.description.length > 512) {
    createError.value = '知识库描述不能超过 512 个字符';
    return;
  }
  creatingKb.value = true;
  createError.value = '';
  try {
    const created = await api.createKnowledgeBase({
      name,
      description: kbForm.description.trim(),
      visibility: kbForm.visibility,
    });
    createOpen.value = false;
    await loadKnowledgeBases();
    const matched = knowledgeBases.value.find((item) => item.id === created.id) || created;
    selectKnowledgeBase(matched);
  } catch (requestError) {
    createError.value = errorMessage(requestError);
  } finally {
    creatingKb.value = false;
  }
}

async function deleteKnowledgeBase(kb) {
  if (!kb || !canDeleteKb.value) return;
  if (!window.confirm(`确认删除知识库「${kb.name}」及其全部文档？此操作不可撤销。`)) return;
  try {
    await api.deleteKnowledgeBase(kb.id);
    if (currentKb.value?.id === kb.id) {
      currentKb.value = null;
      activeTab.value = 'documents';
      jumpTarget.value = null;
    }
    await loadKnowledgeBases();
  } catch (requestError) {
    kbError.value = errorMessage(requestError);
  }
}

function handleAuthenticated(nextAuth) {
  auth.value = nextAuth;
  knowledgeBases.value = [];
  currentKb.value = null;
  activeTab.value = 'documents';
  jumpTarget.value = null;
  loadKnowledgeBases();
}

function logout() {
  clearStoredAuth();
  auth.value = null;
  knowledgeBases.value = [];
  currentKb.value = null;
  activeTab.value = 'documents';
  jumpTarget.value = null;
  sidebarOpen.value = false;
}

function onJumpToDocument(target) {
  if (!target?.documentId) return;
  jumpTarget.value = { ...target, nonce: `${Date.now()}-${Math.random().toString(36).slice(2, 8)}` };
  activeTab.value = 'documents';
  sidebarOpen.value = false;
}

async function onDocumentsChanged() {
  await loadKnowledgeBases({ silent: true });
}

function switchTab(tab) {
  activeTab.value = tab;
}

onMounted(() => {
  window.addEventListener('rag-auth-expired', handleAuthExpired);
  if (isAuthenticated.value) loadKnowledgeBases();
});

onBeforeUnmount(() => {
  window.removeEventListener('rag-auth-expired', handleAuthExpired);
});
</script>

<template>
  <AuthView v-if="!isAuthenticated" @authenticated="handleAuthenticated" />

  <div v-else class="app-shell">
    <header class="topbar">
      <div class="topbar-left">
        <button class="icon-button mobile-menu" type="button" aria-label="打开知识库列表" @click="sidebarOpen = true">
          ☰
        </button>
        <div class="brand-mark">R</div>
        <div class="brand-copy">
          <strong>RAG Knowledge</strong>
          <span>知识库查看台</span>
        </div>
      </div>
      <div class="topbar-right">
        <span class="user-chip">
          <span class="user-dot"></span>
          {{ auth.user?.username }}
        </span>
        <button class="button ghost" type="button" @click="logout">退出登录</button>
      </div>
    </header>

    <div class="workspace">
      <div v-if="sidebarOpen" class="sidebar-backdrop" @click="sidebarOpen = false"></div>
      <aside class="kb-sidebar" :class="{ open: sidebarOpen }">
        <div class="sidebar-head">
          <div>
            <p class="eyebrow">WORKSPACE</p>
            <h1>知识库</h1>
          </div>
          <button class="icon-button" type="button" aria-label="刷新知识库列表" :disabled="kbLoading" @click="loadKnowledgeBases()">
            ↻
          </button>
        </div>

        <button class="button primary block" type="button" @click="openCreateKb">＋ 新建知识库</button>

        <p v-if="kbError" class="inline-alert error" role="alert">{{ kbError }}</p>

        <div v-if="kbLoading && !knowledgeBases.length" class="panel-loading">
          <span class="spinner"></span>
          <span>正在加载知识库…</span>
        </div>
        <div v-else-if="!knowledgeBases.length" class="kb-empty">
          <p>还没有知识库</p>
          <span>新建一个知识库，上传资料后就能开始检索问答。</span>
        </div>
        <div v-else class="kb-list">
          <div
            v-for="kb in knowledgeBases"
            :key="kb.id"
            class="kb-item"
            :class="{ active: currentKb?.id === kb.id }"
          >
            <button class="kb-select" type="button" @click="selectKnowledgeBase(kb)">
              <span class="kb-icon">▦</span>
              <span class="kb-copy">
                <strong>{{ kb.name }}</strong>
                <span>
                  {{ kb.documentCount }} 篇文档
                  <template v-if="kb.visibility === 'PUBLIC'"> · 公开</template>
                </span>
              </span>
            </button>
            <button
              v-if="Number(kb.ownerId) === Number(currentUserId)"
              class="icon-button danger subtle"
              type="button"
              aria-label="删除知识库"
              @click="deleteKnowledgeBase(kb)"
            >
              ×
            </button>
          </div>
        </div>

        <div class="sidebar-foot">
          <span>RAG 项目演示</span>
          <span>Vue 3 · PDF.js</span>
        </div>
      </aside>

      <main class="workspace-main">
        <div v-if="kbLoading && !knowledgeBases.length" class="panel page-loading">
          <span class="spinner"></span>
          <span>正在准备工作区…</span>
        </div>
        <div v-else-if="!currentKb" class="panel welcome-panel">
          <div class="welcome-art">R</div>
          <h2>开始查看知识库</h2>
          <p>创建一个知识库并上传文档，随后可以查看自动摘要、版本与切片，测试检索，或基于引用进行问答。</p>
          <button class="button primary" type="button" @click="openCreateKb">新建第一个知识库</button>
        </div>
        <template v-else>
          <section class="kb-hero">
            <div class="kb-hero-main">
              <p class="eyebrow">KNOWLEDGE BASE</p>
              <h2>{{ currentKb.name }}</h2>
              <p class="kb-desc">{{ currentKb.description || '这个知识库还没有填写描述。' }}</p>
              <div class="kb-meta">
                <span :class="['pill', currentKb.visibility === 'PUBLIC' ? 'public' : 'private']">
                  {{ currentKb.visibility === 'PUBLIC' ? '公开知识库' : '私有知识库' }}
                </span>
                <span>{{ currentKb.documentCount }} 篇文档</span>
                <span>更新于 {{ new Date(currentKb.updatedAt).toLocaleDateString('zh-CN') }}</span>
              </div>
            </div>
            <div class="kb-hero-actions">
              <button v-if="canDeleteKb" class="button danger-ghost" type="button" @click="deleteKnowledgeBase(currentKb)">
                删除知识库
              </button>
            </div>
          </section>

          <nav class="view-tabs" aria-label="知识库视图">
            <button
              v-for="tab in TABS"
              :key="tab.key"
              class="view-tab"
              :class="{ active: activeTab === tab.key }"
              type="button"
              :aria-current="activeTab === tab.key ? 'page' : undefined"
              @click="switchTab(tab.key)"
            >
              <span class="view-tab-icon">{{ tab.icon }}</span>
              {{ tab.label }}
            </button>
            <span class="view-tabs-hint">{{ activeTabMeta.label }}视图 · 当前知识库</span>
          </nav>

          <div v-show="activeTab === 'documents'" class="view-panel">
            <DocumentsView
              :key="currentKb.id"
              :kb-id="currentKb.id"
              :can-write="canWriteKb"
              :jump-target="jumpTarget"
              @documents-changed="onDocumentsChanged"
            />
          </div>
          <div v-show="activeTab === 'retrieval'" class="view-panel">
            <RetrievalView :key="`retrieval-${currentKb.id}`" :kb-id="currentKb.id" @jump="onJumpToDocument" />
          </div>
          <div v-show="activeTab === 'chat'" class="view-panel">
            <ChatView :key="`chat-${currentKb.id}`" :kb-id="currentKb.id" @jump="onJumpToDocument" />
          </div>
        </template>
      </main>
    </div>

    <div v-if="createOpen" class="modal-backdrop" @click.self="closeCreateKb">
      <section class="modal" role="dialog" aria-modal="true" aria-labelledby="create-kb-title">
        <div class="modal-head">
          <div>
            <p class="eyebrow">NEW KNOWLEDGE BASE</p>
            <h2 id="create-kb-title">新建知识库</h2>
          </div>
          <button class="icon-button" type="button" aria-label="关闭" :disabled="creatingKb" @click="closeCreateKb">×</button>
        </div>
        <form class="modal-body" @submit.prevent="createKnowledgeBase">
          <label class="field-label" for="kb-name">名称</label>
          <input id="kb-name" v-model="kbForm.name" class="text-input" maxlength="64" placeholder="例如：产品手册 / 课程资料" autofocus />
          <label class="field-label" for="kb-description">描述（可选）</label>
          <textarea
            id="kb-description"
            v-model="kbForm.description"
            class="text-area"
            rows="3"
            maxlength="512"
            placeholder="简单描述这个知识库放什么资料"
          ></textarea>
          <span class="field-label">可见性</span>
          <div class="visibility-options">
            <label class="radio-card">
              <input v-model="kbForm.visibility" type="radio" value="PRIVATE" />
              <span><strong>私有</strong><small>只有自己可以读写</small></span>
            </label>
            <label class="radio-card">
              <input v-model="kbForm.visibility" type="radio" value="PUBLIC" />
              <span><strong>公开</strong><small>登录用户可检索与问答</small></span>
            </label>
          </div>
          <p v-if="createError" class="inline-alert error" role="alert">{{ createError }}</p>
          <div class="modal-actions">
            <button class="button ghost" type="button" :disabled="creatingKb" @click="closeCreateKb">取消</button>
            <button class="button primary" type="submit" :disabled="creatingKb">
              {{ creatingKb ? '创建中…' : '创建知识库' }}
            </button>
          </div>
        </form>
      </section>
    </div>
  </div>
</template>
