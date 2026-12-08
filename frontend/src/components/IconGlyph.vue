<script setup lang="ts">
const paths = {
  search: 'M21 21l-4.4-4.4M19 11a8 8 0 1 1-16 0 8 8 0 0 1 16 0Z',
  pin: 'M20 10c0 5-8 11-8 11S4 15 4 10a8 8 0 1 1 16 0ZM15 10a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  calendar: 'M8 3v4m8-4v4M4 10h16M6 5h12a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2Z',
  clock: 'M12 7v5l3 2M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Z',
  bell: 'M18 8a6 6 0 0 0-12 0c0 6-2 7-2 8h16c0-1-2-2-2-8M10 20a2 2 0 0 0 4 0',
  user: 'M4 21v-2a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4v2M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  heart: 'M20.7 5.5a5.2 5.2 0 0 0-7.4 0L12 6.8l-1.3-1.3a5.2 5.2 0 0 0-7.4 7.4L12 21l8.7-8.1a5.2 5.2 0 0 0 0-7.4Z',
  share: 'M12 15V3m-4 4 4-4 4 4M7 11H5a2 2 0 0 0-2 2v6a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-6a2 2 0 0 0-2-2h-2',
  sparkles: 'M9 3l1.8 5.2L16 10l-5.2 1.8L9 17l-1.8-5.2L2 10l5.2-1.8L9 3Zm10 9 1 2.5 2.5 1-2.5 1L19 19l-1-2.5-2.5-1 2.5-1 1-2.5ZM19 3v4m-2-2h4',
  chevron: 'm9 6 6 6-6 6',
  chevronLeft: 'm15 6-6 6 6 6',
  chevronsLeft: 'M11 17 6 12l5-5M18 17l-5-5 5-5',
  chevronsRight: 'M6 17l5-5-5-5M13 17l5-5-5-5',
  chevronDown: 'm6 9 6 6 6-6',
  arrowRight: 'M5 12h14m-6-6 6 6-6 6',
  arrowUpRight: 'M7 17 17 7M9 7h8v8',
  close: 'm6 6 12 12M18 6 6 18',
  filter: 'M4 7h16M7 12h10m-7 5h4',
  map: 'm3 6 6-3 6 3 6-3v15l-6 3-6-3-6 3V6Zm6-3v15m6-12v15',
  check: 'm5 12 4 4L19 6',
  alert: 'M12 8v5m0 3h.01M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Z',
  tag: 'M12 3H5a2 2 0 0 0-2 2v7l9 9 9-9-9-9ZM7.5 8.5h.01',
  compass: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18Zm3.6-12.6-2.2 5.4-5.4 2.2 2.2-5.4 5.4-2.2Z',
  ticket: 'M3 9V7a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v2a2 2 0 0 0 0 6v2a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-2a2 2 0 0 0 0-6ZM13 5v2m0 4v2m0 4v2',
  menu: 'M4 7h16M4 12h16M4 17h16',
  plus: 'M12 5v14M5 12h14',
  home: 'M3 10.5 12 3l9 7.5V20a1 1 0 0 1-1 1h-5.5v-6.5h-5V21H4a1 1 0 0 1-1-1v-9.5Z',
  layers: 'm12 3 9 4.5-9 4.5-9-4.5L12 3Zm0 9 9 4.5-9 4.5-9-4.5',
  edit: 'M16.5 3.5a2.1 2.1 0 0 1 3 3L8 18l-4 1 1-4 11.5-11.5Z',
  trash: 'M4 7h16M10 11v6m4-6v6M6 7l1 13a2 2 0 0 0 2 2h6a2 2 0 0 0 2-2l1-13M9 7V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v3',
  eye: 'M2 12s3.8-6 10-6 10 6 10 6-3.8 6-10 6-10-6-10-6Zm10 3a3 3 0 1 0 0-6 3 3 0 0 0 0 6Z',
  send: 'M22 2 11 13M22 2l-7 20-4-9-9-4 20-7Z',
  sport: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18ZM5.5 6.8c2.6 2.1 2.6 8.3 0 10.4M18.5 6.8c-2.6 2.1-2.6 8.3 0 10.4M12 3v18',
  palette: 'M12 3a9 9 0 0 0 0 18h1.5a2.5 2.5 0 0 0 0-5H12a2 2 0 0 1 0-4h4.5A4.5 4.5 0 0 0 12 3Zm-4 7h.01M9.5 6.5h.01M14.5 6.5h.01',
  coffee: 'M4 8h12v7a4 4 0 0 1-4 4H8a4 4 0 0 1-4-4V8Zm12 1h2a2.5 2.5 0 0 1 0 5h-2M7 4v2m5-2v2',
  mountain: 'm3 19 6.2-10.4a1 1 0 0 1 1.7 0L14 14l2.2-3.3a1 1 0 0 1 1.6 0L21 19H3Z',
  music: 'M9 18V6l11-2v12M9 18a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0Zm11-2a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0Z',
  book: 'M4 5.5A2.5 2.5 0 0 1 6.5 3H20v17H6.5A2.5 2.5 0 0 0 4 22V5.5Zm0 0V19m4-11h7m-7 4h5',
  shield: 'M12 3 5 6v6c0 5 3.5 8.5 7 9 3.5-.5 7-4 7-9V6l-7-3Z',
  building: 'M4 21h16M6 21V5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v16M9 8h2m2 0h2M9 12h2m2 0h2M10 21v-4h4v4',
  flame: 'M12 3c1.5 3 5 4.8 5 9a5 5 0 1 1-10 0c0-2 1-3.8 2.2-5 .3 1.4 1.2 2.2 2.3 2.5-.6-2.3-.4-4.5.5-6.5Z',
  activity: 'M3 12h4l2.5-6 4 12 2.5-6H21',
  users: 'M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm13 10v-2a4 4 0 0 0-3-3.87M16 3.13a4 4 0 0 1 0 7.75',
  refresh: 'M21 12a9 9 0 1 1-2.64-6.36L21 8m0-5v5h-5',
  copy: 'M9 9h10a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H9a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2ZM5 15H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v1',
  pause: 'M8 5h3v14H8V5Zm5 0h3v14h-3V5Z',
  play: 'm7 5 12 7-12 7V5Z',
  grid: 'M4 4h7v7H4V4Zm9 0h7v7h-7V4ZM4 13h7v7H4v-7Zm9 0h7v7h-7v-7Z',
}

export type IconName = keyof typeof paths

withDefaults(defineProps<{ name: IconName; size?: number }>(), { size: 20 })
</script>

<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="2"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
    focusable="false"
  >
    <path :d="paths[name]" />
  </svg>
</template>
