<script setup lang="ts">
import { RouterLink } from 'vue-router'
</script>

<template>
  <section class="container not-found">
    <p class="not-found__code">404</p>
    <h1>没有找到这个页面</h1>
    <p class="not-found__desc">链接可能已过期，或活动已被移至新的页面。</p>
    <div class="not-found__actions">
      <RouterLink class="btn btn--primary" to="/">返回精选首页</RouterLink>
      <RouterLink class="btn btn--secondary" to="/events">浏览全部活动</RouterLink>
    </div>
  </section>
</template>

<style scoped>
.not-found {
  display: grid;
  justify-items: center;
  gap: var(--space-3);
  padding-block: var(--space-16);
  text-align: center;
}
.not-found__code {
  color: var(--color-brand-mark);
  font-size: var(--text-display);
  font-weight: var(--weight-heavy);
  line-height: 1;
}
h1 {
  font-size: var(--text-2xl);
  font-weight: var(--weight-heavy);
}
.not-found__desc {
  color: var(--color-ink-500);
  font-size: var(--text-base);
}
.not-found__actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
  margin-top: var(--space-3);
}
</style>
