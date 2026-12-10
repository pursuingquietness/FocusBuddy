<script setup>
defineProps({ name: { type: String, required: true } })

// Simple geometric symbols drawn for this component.
const symbols = {
  grid: 'M4 4h16v16H4z M12 4v16 M4 12h16',
  spark: 'M12 3v18 M3 12h18 M6 6l12 12 M18 6 6 18',
  tasks: 'M4 6h2m4 0h10 M4 12h2m4 0h10 M4 18h2m4 0h10',
  timer: 'M12 4a8 8 0 1 0 0 16 8 8 0 0 0 0-16Z M12 7v5l4 2',
  calendar: 'M5 5h14a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1Z M8 3v4m8-4v4M4 10h16',
  clock: 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18Z M12 7v5l3 2',
  chevronDown: 'm6 9 6 6 6-6',
  chevronLeft: 'm15 6-6 6 6 6',
  chevronRight: 'm9 6 6 6-6 6',
  shield: 'M12 3l7 3v5c0 4-2.6 7.4-7 10-4.4-2.6-7-6-7-10V6l7-3Z M9 12l2 2 4-4',
  logout: 'M11 4H5v16h6m-1-8h10m-4-4 4 4-4 4',
  history: 'M5 8a8 8 0 1 1 0 8 M5 4v5h5 M12 8v5h4',
  settings: 'M5 6h14 M5 12h14 M5 18h14 M9 3v6 M15 9v6 M10 15v6',
  user: 'M12 4a4 4 0 1 0 0 8 4 4 0 0 0 0-8Z M5 20c0-7 14-7 14 0',
  arrow: 'M4 12h15m-6-6 6 6-6 6',
  chevron: 'm10 6 5 6-5 6',
  plus: 'M12 5v14 M5 12h14',
  check: 'm4 12 5 5 11-10',
  play: 'M8 5l11 7-11 7z',
  pause: 'M8 5v14 M16 5v14',
  menu: 'M5 6h14 M5 12h14 M5 18h14',
  close: 'm5 5 14 14 M19 5 5 19',
  reset: 'M5 8a8 8 0 1 1 0 8 M5 4v5h5',
  book: 'M12 6C9 4 6 4 3 5v14c3-1 6-1 9 1 3-2 6-2 9-1V5c-3-1-6-1-9 1v14'
}
</script>

<template>
  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor"
    stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" focusable="false">
    <path :d="symbols[name] ?? symbols.grid" />
  </svg>
</template>
