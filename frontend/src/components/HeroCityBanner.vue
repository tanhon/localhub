<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import heroBannerUrl from '../assets/images/hero-banner.jpg'
import IconGlyph from './IconGlyph.vue'

defineProps<{
  selectedCity: string
  cities: string[]
}>()

const emit = defineEmits<{
  selectCity: [city: string]
}>()

const menuOpen = ref(false)
const dropdownRef = ref<HTMLElement>()
const triggerRef = ref<HTMLButtonElement>()

function toggleMenu() {
  menuOpen.value = !menuOpen.value
}

function closeMenu(restoreFocus = false) {
  if (!menuOpen.value) return
  menuOpen.value = false
  if (restoreFocus) triggerRef.value?.focus()
}

function chooseCity(city: string) {
  menuOpen.value = false
  emit('selectCity', city)
}

function onPointerDown(event: PointerEvent) {
  if (!menuOpen.value) return
  if (dropdownRef.value && !dropdownRef.value.contains(event.target as Node)) {
    menuOpen.value = false
  }
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && menuOpen.value) {
    event.preventDefault()
    closeMenu(true)
  }
}

onMounted(() => {
  document.addEventListener('pointerdown', onPointerDown)
  document.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onPointerDown)
  document.removeEventListener('keydown', onKeydown)
})
</script>

<template>
  <div class="container">
    <nav class="eb-crumbs" aria-label="当前位置">
      <RouterLink to="/">首页</RouterLink>
      <span class="eb-crumbs__sep" aria-hidden="true">/</span>
      <RouterLink to="/events">本地活动</RouterLink>
      <template v-if="selectedCity">
        <span class="eb-crumbs__sep" aria-hidden="true">/</span>
        <span aria-current="page">{{ selectedCity }}活动</span>
      </template>
      <template v-else>
        <span class="eb-crumbs__sep" aria-hidden="true">/</span>
        <span aria-current="page">精选活动</span>
      </template>
    </nav>

    <section class="eb-hero" aria-labelledby="home-hero-title">
      <div class="eb-hero__media" aria-hidden="true">
        <img
          class="eb-hero__bg"
          :src="heroBannerUrl"
          alt=""
          fetchpriority="high"
        />
        <div class="eb-hero__scrim" />
      </div>

      <div class="eb-hero__content">
        <h1 id="home-hero-title" class="eb-hero__title">
          <span class="eb-hero__eyebrow">发现精彩活动</span>
          <span class="eb-hero__place">{{ selectedCity || '同城精选' }}</span>
        </h1>
        <p class="eb-hero__subtitle">
          发现身边的球类运动、音乐演出、手工课程与城市户外活动，随时查看场次并在线报名。
        </p>

        <div ref="dropdownRef" class="eb-hero__city-dropdown">
          <div class="eb-hero__city-split" :class="{ 'is-open': menuOpen }">
            <RouterLink
              id="hero-city-link"
              class="eb-hero__city-main"
              :to="selectedCity ? { path: '/events', query: { city: selectedCity } } : { path: '/events' }"
              :title="selectedCity ? `查看${selectedCity}全部活动` : '查看全部活动'"
            >
              <IconGlyph name="pin" :size="17" />
              <span>{{ selectedCity || '全部城市' }}</span>
            </RouterLink>
            <button
              id="hero-city-trigger"
              ref="triggerRef"
              type="button"
              class="eb-hero__city-toggle"
              :aria-expanded="menuOpen"
              aria-haspopup="menu"
              aria-controls="hero-city-menu"
              aria-label="切换首页展示城市"
              title="切换展示城市"
              @click="toggleMenu"
            >
              <IconGlyph
                name="chevronDown"
                :size="16"
                class="eb-hero__caret"
                :class="{ 'is-open': menuOpen }"
              />
            </button>
          </div>

          <div
            v-if="menuOpen"
            id="hero-city-menu"
            class="eb-city-menu"
            role="menu"
            aria-label="切换首页展示城市"
          >
            <button
              type="button"
              role="menuitem"
              class="eb-city-menu__item eb-city-menu__item--all"
              :class="{ 'is-selected': !selectedCity }"
              @click="chooseCity('')"
            >
              <span class="eb-city-menu__label">
                <IconGlyph name="compass" :size="16" />
                <span>全部城市</span>
              </span>
              <IconGlyph v-if="!selectedCity" name="check" :size="15" class="eb-city-menu__check" />
            </button>

            <div v-if="cities.length" class="eb-city-menu__divider" role="separator" />

            <div v-if="cities.length" class="eb-city-menu__list">
              <button
                v-for="city in cities"
                :key="city"
                type="button"
                role="menuitem"
                class="eb-city-menu__item"
                :class="{ 'is-selected': selectedCity === city }"
                @click="chooseCity(city)"
              >
                <span class="eb-city-menu__label">
                  <IconGlyph name="pin" :size="15" />
                  <span>{{ city }}</span>
                </span>
                <IconGlyph v-if="selectedCity === city" name="check" :size="15" class="eb-city-menu__check" />
              </button>
            </div>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>


<style scoped>
.eb-crumbs {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.45rem;
  min-height: 52px;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.eb-crumbs a {
  color: var(--color-link);
  text-decoration: none;
}
.eb-crumbs a:hover { text-decoration: underline; }
.eb-crumbs__sep { color: var(--color-border-strong); }

.eb-hero {
  position: relative;
  display: flex;
  align-items: center;
  min-height: 380px;
  border-radius: var(--radius-card);
  background: var(--color-surface-dark);
  color: var(--color-ink-inverse);
}
.eb-hero__media {
  position: absolute;
  inset: 0;
  overflow: hidden;
  border-radius: inherit;
  pointer-events: none;
}
.eb-hero__bg {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  object-position: center 42%;
}
.eb-hero__scrim {
  position: absolute;
  inset: 0;
  background: linear-gradient(
    90deg,
    rgba(22, 8, 42, 0.90) 0%,
    rgba(22, 8, 42, 0.76) 38%,
    rgba(22, 8, 42, 0.34) 68%,
    rgba(22, 8, 42, 0.12) 100%
  );
}
.eb-hero__content {
  position: relative;
  z-index: 2;
  max-width: 34rem;
  padding: clamp(1.75rem, 4vw, 3rem);
}
.eb-hero__title {
  display: grid;
  gap: 0.35rem;
  margin: 0 0 var(--space-4);
  color: var(--color-ink-inverse);
}
.eb-hero__eyebrow {
  font-family: var(--font-sans);
  font-size: clamp(0.95rem, 1.45vw, 1.125rem);
  font-weight: var(--weight-semibold);
  line-height: 1.35;
  letter-spacing: var(--tracking-eyebrow);
  color: rgba(255, 255, 255, 0.86);
}
.eb-hero__place {
  font-family: var(--font-display);
  font-size: clamp(2.55rem, 4.8vw, 3.5rem);
  font-weight: var(--weight-heavy);
  line-height: 1.1;
  letter-spacing: var(--tracking-display);
}
.eb-hero__subtitle {
  margin: 0 0 var(--space-6);
  color: rgba(255, 255, 255, 0.9);
  font-size: 0.9375rem;
  font-weight: var(--weight-regular);
  line-height: var(--leading-relaxed);
}

.eb-hero__city-dropdown {
  position: relative;
  display: inline-block;
}
.eb-hero__city-split {
  display: inline-flex;
  align-items: stretch;
  border: 1px solid rgba(255, 255, 255, 0.22);
  border-radius: var(--radius-pill);
  background: var(--color-accent-blue);
  color: var(--color-ink-inverse);
  box-shadow: 0 4px 14px rgba(17, 10, 38, 0.28);
  overflow: hidden;
}
.eb-hero__city-main {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
  min-height: 44px;
  padding: 0 0.95rem 0 1.15rem;
  color: var(--color-ink-inverse);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
  text-decoration: none;
  transition: background-color var(--duration-fast);
}
.eb-hero__city-main:hover {
  background: var(--color-accent-blue-hover);
  color: var(--color-ink-inverse);
}
.eb-hero__city-main:focus-visible {
  outline: none;
  background: var(--color-accent-blue-hover);
  box-shadow: inset 0 0 0 2px rgba(255, 255, 255, 0.72);
}
.eb-hero__city-toggle {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 44px;
  min-height: 44px;
  padding: 0 0.85rem 0 0.7rem;
  border: 0;
  border-left: 1px solid rgba(255, 255, 255, 0.26);
  background: transparent;
  color: var(--color-ink-inverse);
  transition: background-color var(--duration-fast);
}
.eb-hero__city-toggle:hover,
.eb-hero__city-split.is-open .eb-hero__city-toggle {
  background: var(--color-accent-blue-hover);
}
.eb-hero__city-toggle:focus-visible {
  outline: none;
  background: var(--color-accent-blue-hover);
  box-shadow: inset 0 0 0 2px rgba(255, 255, 255, 0.72);
}
.eb-hero__caret {
  transition: transform var(--duration-fast) var(--ease-standard);
}
.eb-hero__caret.is-open {
  transform: rotate(180deg);
}

.eb-city-menu {
  position: absolute;
  top: calc(100% + 10px);
  left: 0;
  z-index: var(--z-popover);
  min-width: 248px;
  max-width: min(300px, calc(100vw - 3rem));
  padding: 6px;
  border: 1px solid var(--color-border-default);
  border-radius: 14px;
  background: var(--color-surface-page);
  color: var(--color-ink-900);
  box-shadow: 0 18px 40px rgba(30, 10, 60, 0.24), 0 4px 12px rgba(30, 10, 60, 0.08);
}
.eb-city-menu__list {
  display: grid;
  gap: 2px;
  max-height: 240px;
  overflow-y: auto;
  scrollbar-width: thin;
}
.eb-city-menu__divider {
  height: 1px;
  margin: 6px 8px;
  background: var(--color-border-subtle);
}
.eb-city-menu__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  width: 100%;
  min-height: 40px;
  padding: 0.5rem 0.75rem;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-align: left;
  transition: background-color var(--duration-fast), color var(--duration-fast);
}
.eb-city-menu__item:hover {
  background: var(--color-surface-subtle);
  color: var(--color-ink-900);
}
.eb-city-menu__item.is-selected {
  background: var(--color-info-bg);
  color: var(--color-link);
}
.eb-city-menu__item--all {
  color: var(--color-ink-900);
  font-weight: var(--weight-bold);
}
.eb-city-menu__label {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
  min-width: 0;
}
.eb-city-menu__hint {
  color: var(--color-link);
  font-size: 0.75rem;
  font-weight: var(--weight-semibold);
  white-space: nowrap;
}
.eb-city-menu__check {
  color: var(--color-link);
  flex: none;
}

@media (max-width: 640px) {
  .eb-hero {
    align-items: flex-end;
    min-height: 360px;
  }
  .eb-hero__scrim {
    background: linear-gradient(
      180deg,
      rgba(22, 8, 42, 0.16) 0%,
      rgba(22, 8, 42, 0.62) 48%,
      rgba(22, 8, 42, 0.92) 100%
    );
  }
}
</style>
