<script setup>
import { computed } from 'vue'
import {
  ArrowRight,
  BookOpen,
  Calendar,
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  Clock,
  History,
  LayoutGrid,
  ListTodo,
  LogOut,
  Menu,
  Pause,
  Play,
  Plus,
  RotateCcw,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Timer,
  User,
  X
} from 'lucide-vue-next'

const props = defineProps({ name: { type: String, required: true } })

const icons = {
  grid: LayoutGrid,
  spark: Sparkles,
  tasks: ListTodo,
  timer: Timer,
  calendar: Calendar,
  clock: Clock,
  chevronDown: ChevronDown,
  chevronLeft: ChevronLeft,
  chevronRight: ChevronRight,
  shield: ShieldCheck,
  logout: LogOut,
  history: History,
  settings: SlidersHorizontal,
  user: User,
  arrow: ArrowRight,
  chevron: ChevronRight,
  plus: Plus,
  check: Check,
  play: Play,
  pause: Pause,
  menu: Menu,
  close: X,
  reset: RotateCcw,
  book: BookOpen
}

const icon = computed(() => icons[props.name] ?? LayoutGrid)
</script>

<template>
  <component :is="icon" :size="18" :stroke-width="1.6" aria-hidden="true" focusable="false" />
</template>
