<template>
  <el-dialog
    v-model="dialogVisible"
    :title="isEdit ? '编辑监测卡口' : '新增监测卡口'"
    width="480px"
    destroy-on-close
  >
    <el-form ref="formRef" :model="form" :rules="rules" label-width="110px">
      <el-form-item v-if="!isEdit" label="卡口编号" prop="stationCode">
        <el-input v-model="form.stationCode" placeholder="留空自动生成，如 JN-009" clearable />
      </el-form-item>
      <el-form-item v-else label="卡口编号">
        <el-input :model-value="form.stationCode" disabled />
      </el-form-item>
      <el-form-item label="卡口名称" prop="stationName">
        <el-input v-model="form.stationName" placeholder="请输入监测卡口名称" />
      </el-form-item>
      <el-form-item label="所属行政区" prop="district">
        <el-select v-model="form.district" style="width: 100%" placeholder="请选择行政区">
          <el-option v-for="d in districts" :key="d" :label="d" :value="d" />
        </el-select>
      </el-form-item>
      <el-form-item label="经度" prop="longitude">
        <el-input-number v-model="form.longitude" :precision="6" :step="0.01" style="width: 100%" />
      </el-form-item>
      <el-form-item label="纬度" prop="latitude">
        <el-input-number v-model="form.latitude" :precision="6" :step="0.01" style="width: 100%" />
      </el-form-item>
      <el-form-item label="拥堵阈值(辆/h)" prop="flowThreshold">
        <el-input-number v-model="form.flowThreshold" :min="1" :step="50" style="width: 100%" />
      </el-form-item>
      <el-form-item label="车速阈值(km/h)" prop="speedThreshold">
        <el-input-number v-model="form.speedThreshold" :min="1" :step="5" :precision="1" style="width: 100%" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="dialogVisible = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="submitStation">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'

const props = defineProps({
  visible: {
    type: Boolean,
    default: false
  },
  station: {
    type: Object,
    default: null
  },
  districts: {
    type: Array,
    default: () => ['历下区', '市中区', '槐荫区', '天桥区', '历城区']
  }
})

const emit = defineEmits(['update:visible', 'saved'])

const formRef = ref(null)
const saving = ref(false)

const form = reactive({
  stationCode: '',
  stationName: '',
  district: '历下区',
  longitude: 117.0412,
  latitude: 36.642,
  flowThreshold: 1100,
  speedThreshold: 25
})

const dialogVisible = computed({
  get: () => props.visible,
  set: (val) => emit('update:visible', val)
})

const isEdit = computed(() => props.station?.id != null)

const rules = {
  stationName: [
    { required: true, message: '请输入卡口名称', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (!value || !String(value).trim()) callback(new Error('卡口名称不能为空白'))
        else callback()
      },
      trigger: 'blur'
    }
  ],
  district: [{ required: true, message: '请选择所属行政区', trigger: 'change' }],
  longitude: [
    { required: true, message: '请输入经度', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value < -180 || value > 180) {
          callback(new Error('经度须在 -180 至 180 之间'))
        } else callback()
      },
      trigger: 'change'
    }
  ],
  latitude: [
    { required: true, message: '请输入纬度', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value < -90 || value > 90) {
          callback(new Error('纬度须在 -90 至 90 之间'))
        } else callback()
      },
      trigger: 'change'
    }
  ],
  flowThreshold: [
    { required: true, message: '请输入拥堵阈值', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value <= 0) {
          callback(new Error('拥堵阈值必须大于 0'))
        } else callback()
      },
      trigger: 'change'
    }
  ],
  speedThreshold: [
    { required: true, message: '请输入车速阈值', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value <= 0) {
          callback(new Error('车速阈值必须大于 0'))
        } else callback()
      },
      trigger: 'change'
    }
  ]
}

function syncFormFromProps() {
  if (props.station?.id != null) {
    form.stationCode = props.station.stationCode || ''
    form.stationName = props.station.stationName || ''
    form.district = props.station.district || '历下区'
    form.longitude = Number(props.station.longitude)
    form.latitude = Number(props.station.latitude)
    form.flowThreshold = Number(props.station.flowThreshold)
    form.speedThreshold = Number(props.station.speedThreshold || 25)
  } else {
    form.stationCode = ''
    form.stationName = ''
    form.district = '历下区'
    form.longitude = 117.0412
    form.latitude = 36.642
    form.flowThreshold = 1100
    form.speedThreshold = 25
  }
}

watch(
  () => props.visible,
  (val) => {
    if (val) syncFormFromProps()
  },
  { immediate: true }
)

async function submitStation() {
  if (!formRef.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  const payload = {
    stationName: form.stationName.trim(),
    district: form.district,
    longitude: form.longitude,
    latitude: form.latitude,
    flowThreshold: form.flowThreshold,
    speedThreshold: form.speedThreshold
  }
  if (!isEdit.value && form.stationCode.trim()) {
    payload.stationCode = form.stationCode.trim()
  }

  saving.value = true
  try {
    if (isEdit.value) {
      await http.put(`/stations/${props.station.id}`, payload)
      ElMessage.success('卡口信息已更新')
    } else {
      await http.post('/stations', payload)
      ElMessage.success('卡口新增成功')
    }
    dialogVisible.value = false
    emit('saved')
  } finally {
    saving.value = false
  }
}
</script>
