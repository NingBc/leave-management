<template>
  <div class="cron-generator">
    <el-form :inline="true" size="small">
      <el-form-item label="执行周期">
        <el-select v-model="frequencyType" style="width: 150px">
          <el-option label="每天" value="daily" />
          <el-option label="工作日（周一至周五）" value="workday" />
          <el-option label="每周" value="weekly" />
          <el-option label="每月" value="monthly" />
          <el-option label="自定义" value="custom" />
        </el-select>
      </el-form-item>

      <!-- 每天 / 工作日：选择时间 -->
      <el-form-item v-if="frequencyType === 'daily' || frequencyType === 'workday'" label="执行时间">
        <el-time-picker
          v-model="dailyTime"
          format="HH:mm"
          value-format="HH:mm"
          placeholder="选择时间"
        />
      </el-form-item>

      <!-- 每周：选择星期几和时间 -->
      <template v-if="frequencyType === 'weekly'">
        <el-form-item label="星期">
          <el-select v-model="weekDay" style="width: 100px">
            <el-option label="周一" value="MON" />
            <el-option label="周二" value="TUE" />
            <el-option label="周三" value="WED" />
            <el-option label="周四" value="THU" />
            <el-option label="周五" value="FRI" />
            <el-option label="周六" value="SAT" />
            <el-option label="周日" value="SUN" />
          </el-select>
        </el-form-item>
        <el-form-item label="执行时间">
          <el-time-picker
            v-model="weeklyTime"
            format="HH:mm"
            value-format="HH:mm"
            placeholder="选择时间"
           
          />
        </el-form-item>
      </template>

      <!-- 每月：选择日期和时间 -->
      <template v-if="frequencyType === 'monthly'">
        <el-form-item label="日期">
          <el-input-number v-model="monthDay" :min="1" :max="31" style="width: 80px" />
        </el-form-item>
        <el-form-item label="执行时间">
          <el-time-picker
            v-model="monthlyTime"
            format="HH:mm"
            value-format="HH:mm"
            placeholder="选择时间"
           
          />
        </el-form-item>
      </template>

      <!-- 自定义：手动输入 -->
      <el-form-item v-if="frequencyType === 'custom'" label="Cron表达式">
        <el-input v-model="customCron" style="width: 200px" placeholder="0 0 10 ? * MON" />
      </el-form-item>
    </el-form>

    <div class="cron-result">
      <span class="cron-desc">{{ cronDescription }}</span>
      <code class="cron-code">{{ cronExpression }}</code>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, watch } from 'vue'

const props = defineProps({
  modelValue: {
    type: String,
    default: '0 0 10 * * ?'
  }
})

const emit = defineEmits(['update:modelValue'])

const frequencyType = ref('daily')
const dailyTime = ref('10:00')
const weekDay = ref('MON')
const weeklyTime = ref('10:00')
const monthDay = ref(1)
const monthlyTime = ref('10:00')
const customCron = ref('')

const SINGLE_WEEKDAYS = new Set(['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN'])

// Function definitions before computed properties
const generateCronExpression = () => {
  if (frequencyType.value === 'daily') {
    const [hour, minute] = (dailyTime.value || '10:00').split(':')
    return `0 ${minute} ${hour} * * ?`
  } else if (frequencyType.value === 'workday') {
    const [hour, minute] = (dailyTime.value || '01:30').split(':')
    return `0 ${minute} ${hour} ? * MON-FRI`
  } else if (frequencyType.value === 'weekly') {
    const [hour, minute] = (weeklyTime.value || '10:00').split(':')
    return `0 ${minute} ${hour} ? * ${weekDay.value}`
  } else if (frequencyType.value === 'monthly') {
    const [hour, minute] = (monthlyTime.value || '10:00').split(':')
    return `0 ${minute} ${hour} ${monthDay.value} * ?`
  }
  return ''
}

// Function to parse cron expression back to UI state
const parseCron = (cron) => {
  if (!cron) {
    frequencyType.value = 'daily'
    dailyTime.value = '10:00'
    weekDay.value = 'MON'
    weeklyTime.value = '10:00'
    monthDay.value = 1
    monthlyTime.value = '10:00'
    customCron.value = ''
    return
  }

  const parts = cron.trim().split(/\s+/)
  if (parts.length < 6) {
    frequencyType.value = 'custom'
    customCron.value = cron
    return
  }

  const [sec, min, hour, dayOfMonth, month, dayOfWeek] = parts
  if (sec !== '0' || [min, hour].some(v => /[*/,-]/.test(v))) {
    frequencyType.value = 'custom'
    customCron.value = cron
    return
  }

  // Time string format HH:mm
  const timeStr = `${hour.padStart(2, '0')}:${min.padStart(2, '0')}`

  // Check Daily: 0 min hour * * ?
  if (dayOfMonth === '*' && month === '*' && (dayOfWeek === '?' || dayOfWeek === '*')) {
    frequencyType.value = 'daily'
    dailyTime.value = timeStr
  }
  // Check Workday: 0 min hour ? * MON-FRI
  else if ((dayOfMonth === '?' || dayOfMonth === '*') && month === '*' && (dayOfWeek === 'MON-FRI' || dayOfWeek === '2-6')) {
    frequencyType.value = 'workday'
    dailyTime.value = timeStr
  }
  // Check Weekly: 0 min hour ? * MON
  else if (dayOfMonth === '?' && month === '*' && SINGLE_WEEKDAYS.has(dayOfWeek)) {
    frequencyType.value = 'weekly'
    weekDay.value = dayOfWeek
    weeklyTime.value = timeStr
  }
  // Check Monthly: 0 min hour dayOfMonth * ?
  else if (/^\d+$/.test(dayOfMonth) && month === '*' && dayOfWeek === '?') {
    frequencyType.value = 'monthly'
    monthDay.value = parseInt(dayOfMonth, 10)
    monthlyTime.value = timeStr
  }
  // Custom
  else {
    frequencyType.value = 'custom'
    customCron.value = cron
  }
}

const cronExpression = computed(() => {
  if (frequencyType.value === 'custom') {
    return customCron.value
  }
  return generateCronExpression()
})

const cronDescription = computed(() => {
  if (frequencyType.value === 'daily') {
    return `每天 ${dailyTime.value} 执行`
  } else if (frequencyType.value === 'workday') {
    return `工作日（周一至周五） ${dailyTime.value} 执行`
  } else if (frequencyType.value === 'weekly') {
    const dayNames = { MON: '周一', TUE: '周二', WED: '周三', THU: '周四', FRI: '周五', SAT: '周六', SUN: '周日' }
    return `每${dayNames[weekDay.value] || weekDay.value} ${weeklyTime.value} 执行`
  } else if (frequencyType.value === 'monthly') {
    return `每月${monthDay.value}号 ${monthlyTime.value} 执行`
  } else {
    return '自定义 Cron 表达式'
  }
})

// Watch cron expression and emit changes
watch(cronExpression, (newVal) => {
  if (newVal !== props.modelValue) {
    emit('update:modelValue', newVal)
  }
})

// Initialize and respond to prop changes
watch(() => props.modelValue, (newVal) => {
  // Only parse if the value is different from the current generated one
  // to avoid infinite loops and unnecessary UI updates while typing in custom mode
  if (newVal !== cronExpression.value) {
    parseCron(newVal)
  }
}, { immediate: true })

</script>

<style scoped>
.cron-generator {
  width: 100%;
  padding: 12px;
  background: var(--bg-sunken);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}

.cron-generator :deep(.el-form-item) {
  margin-bottom: 8px;
}

.cron-result {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 4px;
  padding: 10px 12px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
}

.cron-desc {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}

.cron-code {
  font-family: var(--font-num);
  font-size: 12px;
  color: var(--text-muted);
}

@media screen and (max-width: 767px) {
  /* inline 表单在手机上会把选择器挤成一条缝 */
  .cron-generator :deep(.el-form--inline .el-form-item) {
    display: flex;
    width: 100%;
    margin-right: 0;
  }

  .cron-generator :deep(.el-form-item__content) {
    flex: 1;
  }

  .cron-generator :deep(.el-select),
  .cron-generator :deep(.el-input),
  .cron-generator :deep(.el-date-editor) {
    width: 100% !important;
  }
}
</style>
