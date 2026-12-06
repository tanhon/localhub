<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, useId } from 'vue'

defineProps<{
  title: string
  message: string
  confirmLabel: string
  busy?: boolean
}>()

const emit = defineEmits<{ confirm: []; dismiss: [] }>()
const dialog = ref<HTMLDialogElement>()
const dismissButton = ref<HTMLButtonElement>()
const titleId = useId()
const messageId = useId()
let previousFocus: HTMLElement | null = null

onMounted(() => {
  previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  dialog.value?.showModal()
  dismissButton.value?.focus()
})

onBeforeUnmount(() => {
  dialog.value?.close()
  if (previousFocus?.isConnected) previousFocus.focus()
})
</script>

<template>
  <dialog
    ref="dialog"
    class="confirm-dialog"
    role="dialog"
    aria-modal="true"
    :aria-labelledby="titleId"
    :aria-describedby="messageId"
    :aria-busy="busy || undefined"
    @cancel.prevent="!busy && emit('dismiss')"
  >
    <h2 :id="titleId">{{ title }}</h2>
    <p :id="messageId">{{ message }}</p>
    <div class="dialog-actions">
      <button ref="dismissButton" type="button" class="btn btn--secondary" :disabled="busy" @click="emit('dismiss')">
        返回
      </button>
      <button type="button" class="btn btn--danger" :disabled="busy" :aria-busy="busy || undefined" @click="emit('confirm')">
        {{ busy ? '正在取消…' : confirmLabel }}
      </button>
    </div>
  </dialog>
</template>

<style scoped>
.confirm-dialog {
  width: min(28rem, calc(100% - 2rem));
  padding: var(--space-6);
  border: 0;
  border-radius: var(--radius-modal);
  color: var(--color-ink-700);
  background: var(--color-surface-card);
}

.confirm-dialog::backdrop { background: var(--color-surface-scrim); }
.confirm-dialog h2 { margin: 0; font-size: var(--text-xl); }
.confirm-dialog p { margin: var(--space-3) 0 var(--space-6); }

.dialog-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: var(--space-3);
}
</style>
