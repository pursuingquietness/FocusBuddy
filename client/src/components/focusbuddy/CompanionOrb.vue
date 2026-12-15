<script setup>
import { useId } from 'vue'
defineProps({ state: { type: String, default: 'ready' } })
const grain = useId()
</script>

<template>
  <span class="buddy-orb" aria-hidden="true" :data-state="state" :class="'is-' + state">
    <svg viewBox="0 0 160 160">
      <filter :id="grain"><feTurbulence type="fractalNoise" baseFrequency=".85" numOctaves="3" /></filter>
      <rect width="160" height="160" :filter="'url(#' + grain + ')'" opacity=".17" />
      <path d="M4 124 C47 65 115 142 149 37 C124 121 60 68 15 141Z" fill="#fff" opacity=".58" />
    </svg>
    <i />
  </span>
</template>

<style scoped>
.buddy-orb {
  position: relative; display: inline-block; width: 1em; height: 1em; flex: none; border-radius: 50%;
  background: radial-gradient(ellipse at 26% 110%, #c0efe7, transparent 44%),
    radial-gradient(ellipse at 98% 82%, #ffdbeb, transparent 49%),
    radial-gradient(ellipse at 2% 44%, #94cef9, transparent 62%), linear-gradient(135deg,#b3ddff,#a4bdf6 46%,#dac8fb 77%);
  box-shadow: inset .02em .02em .11em #ffffffa8, inset -.05em -.04em .14em #ffffff85, 0 .16em .18em -.12em #6584b280;
}
.buddy-orb svg { display: block; width: 100%; height: 100%; border-radius: 50%; overflow: hidden; }
path { filter: drop-shadow(0 0 4px white); }
i { position: absolute; top: 36%; left: 39%; width: 5%; height: 12%; background: #203656; border-radius: 1em; box-shadow: .17em 0 #203656; }
.is-running { scale: .86; }
.is-running i { top: 42%; left: 36%; width: 10%; height: 2.5%; box-shadow: .18em 0 #203656; }
.is-helping, .is-celebrate { filter: brightness(1.08) drop-shadow(0 0 .12em #93bafa80); }
.is-resting { opacity: .68; filter: saturate(.72) brightness(.95); }
.is-celebrate i { left: 35%; width: 30%; background: none; box-shadow: none; }
.is-celebrate i::before, .is-celebrate i::after {
  content: ''; position: absolute; top: 25%; left: 0; width: 36%; height: 72%;
  border-top: .032em solid #203656; border-radius: 50%;
}
.is-celebrate i::after { left: 64%; }
.is-celebrate::after {
  content: ''; position: absolute; top: 8%; right: 2%; width: .06em; height: .06em;
  border-radius: 50%; background: #ffc871; box-shadow: .09em .14em #9ec6fa, -.96em .08em #bca5ee;
}
@media (prefers-reduced-motion: no-preference) {
  .buddy-orb { animation: breathe 5s ease-in-out infinite; transition: scale 180ms, filter 180ms, opacity 180ms; }
  path { animation: shimmer 5s ease-in-out infinite alternate; }
  .is-ready i { animation: blink 6s infinite; }
}
@media (prefers-reduced-motion: reduce) {
  .buddy-orb, path, i { animation: none; transition: none; }
}
@keyframes breathe { 50% { transform: translateY(-.04em) scale(1.025); } }
@keyframes shimmer { to { transform: translateY(-6%); opacity: .24; } }
@keyframes blink { 0%, 51%, 55%, 100% { transform: scaleY(1); } 53% { transform: scaleY(.12); } }
</style>
