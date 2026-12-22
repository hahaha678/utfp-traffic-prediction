import * as echarts from 'echarts/core'
import { BarChart, EffectScatterChart, LineChart } from 'echarts/charts'
import {
  GeoComponent,
  GridComponent,
  LegendComponent,
  LegendScrollComponent,
  MarkLineComponent,
  TooltipComponent
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([
  LineChart,
  BarChart,
  EffectScatterChart,
  GeoComponent,
  GridComponent,
  TooltipComponent,
  LegendComponent,
  LegendScrollComponent,
  MarkLineComponent,
  CanvasRenderer
])

export default echarts
