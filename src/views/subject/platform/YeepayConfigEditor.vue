<script setup lang="ts">
defineOptions({
  name: 'YeepayConfigEditor'
});

import { computed, reactive, ref, watch } from 'vue';
import { NAlert, NButton, NForm, NFormItem, NInput, NModal, NTag } from 'naive-ui';
import { fetchYeepayConfig, saveYeepayConfig } from '@/service/api/crud';

/**
 * 易宝支付配置弹窗。
 *
 * <p><b>为什么单独一个弹窗，而不是塞进「平台主体」编辑表单</b>：
 * 易宝配置全局唯一（固定 subjectId=1），与列表里选中哪一行无关；
 * 而且私钥、商编这些字段需要较多说明文字（从哪拿、保存后要重启），
 * 混进主体表单会让「编辑主体」的语义变模糊。
 *
 * <p><b>私钥永不回显</b>：后端只返回 {@code privateKeyConfigured}，
 * 所以私钥输入框始终为空，留空表示「不修改」。想换私钥就重新粘贴。
 *
 * <p><b>保存后需重启 trade-service</b>：配置在 {@code ApplicationReadyEvent}
 * 时加载一次，不做热更新。这是既定设计的取舍（配置低频变更，
 * 换来行为确定、避免「配置半更新」中间态），因此保存成功后必须明确提示。
 */

const props = defineProps<{ show: boolean }>();

const emit = defineEmits<{
  'update:show': [boolean];
  saved: [];
}>();

const loading = ref(false);
const submitting = ref(false);

/** 后端只读视图：私钥只给「是否已配置」布尔值。 */
const current = reactive<{
  appKey: string;
  merchantNo: string;
  platformMerchantNo: string;
  yopPublicKey: string;
  privateKeyConfigured: boolean;
}>({
  appKey: '',
  merchantNo: '',
  platformMerchantNo: '',
  yopPublicKey: '',
  privateKeyConfigured: false
});

/** 私钥输入框：始终从空开始，留空即不修改。 */
const privateKeyInput = ref('');

const isFullyConfigured = computed(() => Boolean(current.appKey && current.merchantNo && current.privateKeyConfigured));

/** 两个商编相同时给出业务说明：服务商自任平台商是合法模式，不是配置错误。 */
const sameMerchantNo = computed(
  () =>
    Boolean(current.merchantNo) &&
    Boolean(current.platformMerchantNo) &&
    current.merchantNo === current.platformMerchantNo
);

async function load() {
  loading.value = true;
  privateKeyInput.value = '';
  try {
    const data = await fetchYeepayConfig(1);
    current.appKey = data.appKey ?? '';
    current.merchantNo = data.merchantNo ?? '';
    current.platformMerchantNo = data.platformMerchantNo ?? '';
    current.yopPublicKey = data.yopPublicKey ?? '';
    current.privateKeyConfigured = Boolean(data.privateKeyConfigured);
  } catch (error: any) {
    window.$message?.error(error?.message || '易宝配置加载失败');
  } finally {
    loading.value = false;
  }
}

// 每次打开都重新拉取，避免显示过期状态（配置可能被别人改过）
watch(
  () => props.show,
  show => {
    if (show) void load();
  },
  { immediate: true }
);

/** 轻量校验：只拦明显错误，格式细节交给后端与易宝。 */
function validate(): string | null {
  if (!current.appKey.trim()) return '请填写易宝应用标识（appKey）';
  if (!current.appKey.trim().startsWith('app_')) {
    return '易宝应用标识通常以 app_ 开头，请确认没有填错（如填成了商编）';
  }
  if (!current.merchantNo.trim()) return '请填写服务商主商编';
  if (!/^\d+$/.test(current.merchantNo.trim())) return '服务商主商编应为纯数字';
  if (current.platformMerchantNo.trim() && !/^\d+$/.test(current.platformMerchantNo.trim())) {
    return '平台商商编应为纯数字';
  }
  if (!current.privateKeyConfigured && !privateKeyInput.value.trim()) {
    return '请粘贴易宝商户私钥（首次配置必填）';
  }
  return null;
}

async function submit() {
  const invalid = validate();
  if (invalid) {
    window.$message?.warning(invalid);
    return;
  }

  const payload: Parameters<typeof saveYeepayConfig>[0] = {
    subjectId: 1,
    appKey: current.appKey.trim(),
    merchantNo: current.merchantNo.trim(),
    platformMerchantNo: current.platformMerchantNo.trim(),
    yopPublicKey: current.yopPublicKey.trim()
  };
  // 只有真的输入了才传 privateKey：不传表示不修改，传空串会覆盖成空
  const plainPrivateKey = privateKeyInput.value.trim();
  if (plainPrivateKey) payload.privateKey = plainPrivateKey;

  submitting.value = true;
  try {
    const result = await saveYeepayConfig(payload);
    current.privateKeyConfigured = Boolean(result?.privateKeyConfigured ?? true);
    privateKeyInput.value = '';
    window.$message?.success('易宝配置已保存');
    // 保存 ≠ 生效：配置在 trade-service 启动时加载一次
    window.$dialog?.info({
      title: '配置已保存，需重启生效',
      content:
        '易宝配置在 trade-service 启动时加载一次。请重启 trade-service 后，在日志中确认出现「易宝配置加载完成」。',
      positiveText: '我知道了'
    });
    emit('saved');
    emit('update:show', false);
  } catch (error: any) {
    window.$message?.error(error?.message || '易宝配置保存失败');
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <NModal :show="show" preset="card" title="易宝支付配置" class="w-720px" @update:show="emit('update:show', $event)">
    <NAlert v-if="loading" type="info" :bordered="false" class="mb-16px">正在加载配置…</NAlert>

    <NAlert v-else-if="!isFullyConfigured" type="warning" :bordered="false" class="mb-16px">
      易宝通道尚未配置完整。必需项：应用标识、服务商主商编、商户私钥。
    </NAlert>
    <NAlert v-else type="success" :bordered="false" class="mb-16px">
      易宝配置已齐全，重启 trade-service 后即可启用。
    </NAlert>

    <NForm label-placement="left" :label-width="120">
      <NFormItem label="应用标识 appKey" required>
        <NInput v-model:value="current.appKey" placeholder="易宝开放平台 → 应用管理，形如 app_10094363805" />
      </NFormItem>

      <NFormItem label="服务商主商编" required>
        <NInput v-model:value="current.merchantNo" placeholder="签约时分配的主商编，纯数字" />
      </NFormItem>

      <NFormItem label="平台商商编">
        <NInput v-model:value="current.platformMerchantNo" placeholder="收款与分账的交易商编，纯数字" />
        <div class="field-hint">
          用户付款进入该商编的「待分账账户」，也是分账时平台份额的 ledgerNo。 服务商自任平台商时可与上方主商编相同。
        </div>
        <div v-if="sameMerchantNo" class="field-hint field-hint--ok">
          <NTag size="small" type="success" :bordered="false">服务商自任平台商</NTag>
          两个商编相同属于合法配置，平台资金与代收代付需靠账内科目区分。
        </div>
      </NFormItem>

      <NFormItem label="商户私钥" required>
        <div class="private-key-field">
          <div class="private-key-status">
            <NTag v-if="current.privateKeyConfigured" size="small" type="success" :bordered="false">已配置</NTag>
            <NTag v-else size="small" type="warning" :bordered="false">未配置</NTag>
          </div>
          <NInput
            v-model:value="privateKeyInput"
            type="password"
            show-password-on="click"
            :placeholder="
              current.privateKeyConfigured
                ? '已配置，留空表示不修改；如需更换请重新粘贴'
                : '粘贴易宝开放平台下载的私钥（PEM 头尾可保留）'
            "
          />
          <div class="field-hint">
            支持 RSA2048 与 SM2（国密）两种私钥，系统按内容自动识别，无需手动选择。 私钥以 AES-256-GCM
            加密存储，保存后不会回显。
          </div>
        </div>
      </NFormItem>

      <NFormItem label="易宝平台公钥">
        <NInput v-model:value="current.yopPublicKey" placeholder="用于验证回调签名；留空则由 SDK 远程拉取" />
      </NFormItem>
    </NForm>

    <NAlert type="info" :bordered="false" class="mt-8px">
      保存后需
      <strong>重启 trade-service</strong>
      才会生效（配置在服务启动时加载一次）。
    </NAlert>

    <div class="flex flex-wrap justify-end gap-12px mt-20px">
      <NButton @click="emit('update:show', false)">取消</NButton>
      <NButton type="primary" :loading="submitting" :disabled="loading" @click="submit">保存</NButton>
    </div>
  </NModal>
</template>

<style scoped>
.field-hint {
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.6;
  color: #747570;
}
.field-hint--ok {
  display: flex;
  align-items: center;
  gap: 8px;
  color: #53882c;
}
.private-key-field {
  width: 100%;
}
.private-key-status {
  margin-bottom: 8px;
}
</style>
