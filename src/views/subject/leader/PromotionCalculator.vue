<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import {
  NAlert,
  NButton,
  NCard,
  NForm,
  NFormItem,
  NInputNumber,
  NRadioButton,
  NRadioGroup,
  NSelect,
  NSpin
} from 'naive-ui';
import { fetchPromotionRules } from '@/service/api/promotion';
import type { PromotionRule } from '@/service/api/promotion';
import { formatFen } from '@/views/_shared/render';
import { calculatePromotionSplit, formatRate, hundredths, identityLabel } from './promotion-rules';

const rules = ref<PromotionRule[]>([]);
const loading = ref(false);
const error = ref('');
const paid = ref<number | null>(100);
const cost = ref<number | null>(45);
const orderType = ref<'FIRST' | 'REPEAT'>('FIRST');
const identities = ref<string[]>(['NONE']);
const options = computed(() =>
  rules.value.map(rule => ({ label: rule.name || identityLabel(rule.identity), value: rule.identity }))
);

async function reload() {
  loading.value = true;
  error.value = '';
  try {
    const result = await fetchPromotionRules({ current: 1, size: 100 });
    rules.value = result.records;
    identities.value = identities.value.filter(identity => rules.value.some(rule => rule.identity === identity));
    if (!identities.value.length && rules.value.some(rule => rule.identity === 'NONE')) identities.value = ['NONE'];
  } catch (e: unknown) {
    rules.value = [];
    error.value = e instanceof Error ? e.message : '规则加载失败，请重试';
  } finally {
    loading.value = false;
  }
}

function selectIdentities(next: string[]) {
  if (next.includes('NONE') && next.length > 1) {
    identities.value = identities.value.includes('NONE') ? next.filter(value => value !== 'NONE') : ['NONE'];
  } else {
    identities.value = next;
  }
}

const calculation = computed(() => {
  if (!rules.value.length) return { result: null, reason: '' };
  try {
    const selected = rules.value.filter(rule => identities.value.includes(rule.identity));
    const result = calculatePromotionSplit(
      hundredths(paid.value, '实付金额'),
      hundredths(cost.value, '供货成本'),
      selected,
      orderType.value === 'FIRST'
    );
    return { result, reason: '' };
  } catch (e: unknown) {
    return { result: null, reason: e instanceof Error ? e.message : '无法试算' };
  }
});

const parts = computed(() => {
  const result = calculation.value.result;
  if (!result || !result.orderable) return [];
  return [
    { label: '供应商结算', value: result.cost, className: 'supplier' },
    { label: '归属佣金', value: result.commission, className: 'commission' },
    { label: '区域奖励', value: result.regionReward, className: 'reward' },
    { label: '平台留存', value: result.platform, className: 'platform' }
  ];
});

onMounted(reload);
</script>

<template>
  <NCard title="订单分佣试算" :bordered="false">
    <template #header-extra><NButton size="small" :loading="loading" @click="reload">刷新规则</NButton></template>
    <NSpin :show="loading">
      <NAlert v-if="error" type="error" :show-icon="false">{{ error }}</NAlert>
      <div v-else class="calculator-grid">
        <NForm label-placement="top" class="calculator-form">
          <NFormItem label="商品折后实付(元)">
            <NInputNumber v-model:value="paid" :min="0" :precision="2" class="w-full" />
          </NFormItem>
          <NFormItem label="供应商结算成本(元)">
            <NInputNumber v-model:value="cost" :min="0" :precision="2" class="w-full" />
          </NFormItem>
          <NFormItem label="订单类型">
            <NRadioGroup v-model:value="orderType">
              <NRadioButton value="FIRST">首单</NRadioButton>
              <NRadioButton value="REPEAT">复购</NRadioButton>
            </NRadioGroup>
          </NFormItem>
          <NFormItem label="归属人有效身份（可多选）">
            <NSelect :value="identities" :options="options" multiple filterable @update:value="selectIdentities" />
          </NFormItem>
        </NForm>
        <div class="calculator-result">
          <NAlert v-if="calculation.reason" type="warning" :show-icon="false">{{ calculation.reason }}</NAlert>
          <template v-if="calculation.result">
            <NAlert v-if="!calculation.result.orderable" type="error" :show-icon="false">
              商品实付无法覆盖供货成本及平台最低留存，该订单不应生成分佣。
            </NAlert>
            <template v-else>
              <div class="result-heading">
                资金分配
                <strong>¥{{ formatFen(calculation.result.paid) }}</strong>
              </div>
              <div v-if="calculation.result.paid > 0" class="allocation-bar" aria-label="资金分配占比">
                <div
                  v-for="part in parts"
                  :key="part.label"
                  :class="part.className"
                  :style="{ flexGrow: part.value }"
                />
              </div>
              <div class="result-parts">
                <div v-for="part in parts" :key="part.label" class="result-item">
                  <span>
                    <i :class="part.className" />
                    {{ part.label }}
                  </span>
                  <strong>¥{{ formatFen(part.value) }}</strong>
                </div>
              </div>
              <NAlert
                v-if="
                  calculation.result.commission < calculation.result.nominalCommission ||
                  calculation.result.regionReward < calculation.result.nominalReward
                "
                type="warning"
                :show-icon="false"
              >
                已触发低毛利封顶。
              </NAlert>
            </template>
            <div class="result-meta">
              <span>归属佣金费率 {{ formatRate(calculation.result.commissionRateBps) }}</span>
              <span>平台最低留存 ¥{{ formatFen(calculation.result.minimum) }}</span>
            </div>
            <p class="result-note">
              试算使用当前生效费率，真实订单以创建时锁定的身份和规则快照为准。每日分红另按日结算。
            </p>
          </template>
        </div>
      </div>
    </NSpin>
  </NCard>
</template>

<style scoped>
.calculator-grid {
  display: grid;
  grid-template-columns: minmax(240px, 1fr) minmax(300px, 1.35fr);
  gap: 40px;
}
.calculator-form {
  min-width: 0;
}
.calculator-result {
  min-width: 0;
}
.result-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 16px;
  margin: 6px 0 14px;
}
.result-heading strong {
  font-size: 24px;
  font-variant-numeric: tabular-nums;
}
.allocation-bar {
  display: flex;
  height: 24px;
  border-radius: 8px;
  overflow: hidden;
  margin-bottom: 18px;
}
.allocation-bar > div {
  flex-basis: 0;
  min-width: 0;
}
.supplier {
  background: #94a3b8;
}
.commission {
  background: #eaaa23;
}
.reward {
  background: #9872d5;
}
.platform {
  background: #53882c;
}
.result-parts {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 15px;
}
.result-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--n-border-color);
  border-radius: 8px;
}
.result-item strong {
  font-variant-numeric: tabular-nums;
}
.result-item i {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 3px;
  margin-right: 6px;
}
.result-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
  margin-top: 14px;
}
.result-note {
  opacity: 0.7;
  margin-top: 12px;
  font-size: 13px;
  line-height: 1.6;
}
@media (max-width: 960px) {
  .calculator-grid {
    grid-template-columns: 1fr;
    gap: 20px;
  }
}
</style>
