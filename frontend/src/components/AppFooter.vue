<script setup lang="ts">
import { RouterLink } from 'vue-router'
import { datePresetRange } from '../utils/format'

const todayQuery = datePresetRange('today')
const tomorrowQuery = datePresetRange('tomorrow')
const weekendQuery = datePresetRange('weekend')
</script>

<template>
  <footer class="eb-footer">
    <div class="container eb-footer__grid">
      <div>
        <h2 class="eb-footer__title">发现本地活动</h2>
        <ul>
          <li><RouterLink to="/">本地精选首页</RouterLink></li>
          <li><RouterLink to="/events">全部可预约活动</RouterLink></li>
          <li><RouterLink :to="{ path: '/events', query: weekendQuery }">本周末活动</RouterLink></li>
          <li><RouterLink :to="{ path: '/events', query: todayQuery }">今日活动</RouterLink></li>
          <li><RouterLink :to="{ path: '/events', query: tomorrowQuery }">明日活动</RouterLink></li>
        </ul>
      </div>

      <div>
        <h2 class="eb-footer__title">常用服务</h2>
        <ul>
          <li><RouterLink to="/assistant-entry">AI 活动助手</RouterLink></li>
          <li><RouterLink to="/me">我的预约</RouterLink></li>
          <li><RouterLink :to="{ path: '/me', query: { tab: 'waitlists' } }">我的候补</RouterLink></li>
          <li><RouterLink :to="{ path: '/me', query: { tab: 'notifications' } }">站内通知</RouterLink></li>
        </ul>
      </div>

      <div>
        <h2 class="eb-footer__title">账号与帮助</h2>
        <ul>
          <li><RouterLink to="/login">登录账号</RouterLink></li>
          <li><RouterLink to="/register">免费注册</RouterLink></li>
          <li><RouterLink to="/help">报名与候补常见问题</RouterLink></li>
        </ul>
      </div>

      <div class="eb-footer__brand">
        <p class="eb-footer__wordmark">localhub</p>
        <p class="eb-footer__desc">
          发现身边的同城活动与本地场馆，随时查看场次、在线报名，也可以让 AI 助手帮你挑活动。
        </p>
      </div>
    </div>

    <div class="eb-footer__bottom">
      <div class="container eb-footer__bottom-inner">
        <span>© 2026 LocalHub · 本地活动发现与预约平台</span>
        <span class="eb-footer__region">中国 · 中文（简体）</span>
      </div>
    </div>
  </footer>
</template>

<style scoped>
.eb-footer {
  margin-top: auto;
  background: var(--color-surface-dark);
  color: #DBD7E6;
}
.eb-footer__grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-8);
  padding-block: var(--space-12) var(--space-10);
}
.eb-footer__title {
  margin: 0 0 var(--space-4);
  color: var(--color-ink-inverse);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
}
.eb-footer ul {
  display: grid;
  gap: 0.6rem;
  margin: 0;
  padding: 0;
  list-style: none;
}
.eb-footer a {
  color: #DBD7E6;
  font-size: var(--text-sm);
  text-decoration: none;
}
.eb-footer a:hover {
  color: var(--color-ink-inverse);
  text-decoration: underline;
}
.eb-footer__wordmark {
  margin-bottom: var(--space-3);
  color: var(--color-brand-mark);
  font-family: var(--font-brand);
  font-size: 1.55rem;
  font-weight: var(--weight-heavy);
  letter-spacing: var(--tracking-brand);
}
.eb-footer__desc {
  color: #C7C2D6;
  font-size: var(--text-sm);
  line-height: var(--leading-relaxed);
}
.eb-footer__bottom {
  border-top: 1px solid rgba(255, 255, 255, 0.14);
}
.eb-footer__bottom-inner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding-block: var(--space-5);
  color: #C7C2D6;
  font-size: var(--text-sm);
}
@media (max-width: 900px) {
  .eb-footer__grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 520px) {
  .eb-footer__grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
