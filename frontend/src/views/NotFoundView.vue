<script setup lang="ts">
import { RouterLink } from 'vue-router'
</script>

<template>
  <section class="container not-found">
    <p>404</p>
    <h1>没有找到这个页面</h1>
    <RouterLink class="btn btn--primary" to="/">返回活动发现</RouterLink>
  </section>
</template>

<style scoped>
.not-found { display: grid; justify-items: center; gap: var(--space-4); padding-block: var(--space-12); text-align: center; }
p { color: var(--color-brand-text); font-size: var(--text-3xl); font-weight: var(--weight-bold); }
h1 { font-size: var(--text-xl); }
</style>
