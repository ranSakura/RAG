<script setup>
import { ref } from 'vue';
import { api, setStoredAuth } from '../api';
import { errorMessage } from '../utils';

const emit = defineEmits(['authenticated']);

const mode = ref('login');
const username = ref('');
const password = ref('');
const confirmPassword = ref('');
const submitting = ref(false);
const error = ref('');

function switchMode(nextMode) {
  mode.value = nextMode;
  error.value = '';
  confirmPassword.value = '';
}

function validate() {
  const trimmedUsername = username.value.trim();
  if (!/^[A-Za-z0-9_]{3,32}$/.test(trimmedUsername)) {
    return '用户名需为 3–32 位字母、数字或下划线';
  }
  if (password.value.length < 8 || password.value.length > 64) {
    return '密码长度需为 8–64 位';
  }
  if (mode.value === 'register' && password.value !== confirmPassword.value) {
    return '两次输入的密码不一致';
  }
  return '';
}

async function submit() {
  error.value = validate();
  if (error.value || submitting.value) return;

  submitting.value = true;
  try {
    const credentials = {
      username: username.value.trim(),
      password: password.value,
    };
    if (mode.value === 'register') {
      await api.register(credentials);
    }
    const auth = await api.login(credentials);
    setStoredAuth(auth);
    password.value = '';
    confirmPassword.value = '';
    emit('authenticated', auth);
  } catch (requestError) {
    error.value = errorMessage(requestError);
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <div class="auth-shell">
    <section class="auth-hero">
      <div class="auth-brand">
        <span class="brand-mark large">R</span>
        <span>RAG 查看台</span>
      </div>
      <div class="auth-hero-copy">
        <p class="eyebrow light">RETRIEVAL · CITATION · EXPLAINABILITY</p>
        <h1>把每一次回答，<br />落回可验证的原文。</h1>
        <p class="auth-lead">
          查看文档入库、版本与摘要；用统一检索入口比较召回策略；阅读带引用的回答，
          并直接跳转到 PDF 页面或文本段落中的出处。
        </p>
      </div>
      <ul class="auth-points">
        <li>
          <span class="point-index">01</span>
          <span>文档脉络：解析状态、切片、父块上下文与版本回滚</span>
        </li>
        <li>
          <span class="point-index">02</span>
          <span>检索可视化：VECTOR / HYBRID / Rerank 的结果与得分</span>
        </li>
        <li>
          <span class="point-index">03</span>
          <span>引用可点击：回答中的引用一键回到原文位置</span>
        </li>
      </ul>
      <p class="auth-footnote">github.com/ranSakura/RAG</p>
    </section>

    <section class="auth-panel">
      <form class="auth-card" @submit.prevent="submit">
        <div class="auth-card-head">
          <p class="eyebrow">WELCOME</p>
          <h2>{{ mode === 'login' ? '登录查看台' : '创建账号' }}</h2>
          <p>
            {{ mode === 'login'
              ? '使用 RAG 后端账号登录，查看你的知识库与文档。'
              : '注册后会自动登录。账号仅用于当前 RAG 服务。' }}
          </p>
        </div>

        <label class="field">
          <span>用户名</span>
          <input
            v-model="username"
            name="username"
            autocomplete="username"
            placeholder="3–32 位字母、数字或下划线"
            maxlength="32"
            required
          />
        </label>

        <label class="field">
          <span>密码</span>
          <input
            v-model="password"
            name="password"
            type="password"
            :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
            placeholder="8–64 位"
            minlength="8"
            maxlength="64"
            required
          />
        </label>

        <label v-if="mode === 'register'" class="field">
          <span>确认密码</span>
          <input
            v-model="confirmPassword"
            name="confirmPassword"
            type="password"
            autocomplete="new-password"
            placeholder="再次输入密码"
            minlength="8"
            maxlength="64"
            required
          />
        </label>

        <p v-if="error" class="form-error" role="alert">{{ error }}</p>

        <button class="button primary block" type="submit" :disabled="submitting">
          {{ submitting ? '请稍候…' : (mode === 'login' ? '登录' : '注册并登录') }}
        </button>

        <p class="auth-switch">
          {{ mode === 'login' ? '还没有账号？' : '已有账号？' }}
          <button
            type="button"
            class="text-button"
            @click="switchMode(mode === 'login' ? 'register' : 'login')"
          >
            {{ mode === 'login' ? '创建账号' : '返回登录' }}
          </button>
        </p>
      </form>
    </section>
  </div>
</template>
