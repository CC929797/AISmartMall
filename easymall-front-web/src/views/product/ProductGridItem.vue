<template>
  <div class="product-item-panel" @click="openProduct">
    <Cover :source="data.cover?.split(',')[0]" fit="cover" :scale="1" class="cover"></Cover>
    <div class="product-name">{{ data.productName }}</div>
    <div class="price-panel">
      <Price v-if="displayPrice != null" :price="displayPrice" :size="16"></Price>
      <div v-else class="total-sale">价格未提供</div>
      <div v-if="isRecommendation" class="total-sale">{{ stockLabel }}</div>
      <div v-else class="total-sale">{{ data.totalSale || 0 }}人购买</div>
    </div>
    <template v-if="isRecommendation">
      <div v-if="specifications" class="recommendation-fact" :title="specifications">{{ specifications }}</div>
      <div v-if="data.reasons?.length" class="recommendation-fact">{{ data.reasons.join(' · ') }}</div>
      <div v-if="data.factsReadAt" class="recommendation-fact">查于 {{ new Date(data.factsReadAt).toLocaleString() }}</div>
    </template>
  </div>
</template>

<script setup>
import { computed, getCurrentInstance } from 'vue'
const { proxy } = getCurrentInstance()

const props = defineProps({
  data: {
    type: Object,
    default: {},
  },
  partType: {
    type: String,
    default: 'normal',
  },
})

const isRecommendation = computed(() => props.partType === 'recommendation' && Boolean(props.data.propertyValueIdHash))
const displayPrice = computed(() => isRecommendation.value ? props.data.price ?? props.data.minPrice : props.data.minPrice)
const stockLabel = computed(() => props.data.stock == null ? '库存未提供' : props.data.stock > 0 ? '有货' : '缺货')
const specifications = computed(() => (props.data.specifications || [])
  .map(({ name, value }) => name && name !== '规格' ? `${name} ${value}` : value)
  .join(' · '))

const openProduct = () => {
  const detail = `/detail/${props.data.productId}`
  const sku = isRecommendation.value ? `?sku=${encodeURIComponent(props.data.propertyValueIdHash)}` : ''
  proxy.Utils.jump(detail + sku, false)
}
</script>

<style lang="scss" scoped>
.product-item-panel {
  min-width: 0;
  aspect-ratio: 1;

  .cover {
    :deep() {
      img {
        transition: transform 0.5s ease;
      }
    }

    &:hover {
      :deep() {
        img {
          transform: scale(1.1);
        }
      }
    }
  }

  .product-name {
    font-size: 15px;
    text-overflow: ellipsis;
    white-space: nowrap;
    overflow: hidden;
    margin-top: 5px;
    cursor: pointer;
  }

  .price-panel {
    margin-top: 5px;
    display: flex;
    justify-content: space-between;

    .total-sale {
      font-size: 14px;
      color: var(--text2);
    }
  }

  .recommendation-fact {
    margin-top: 4px;
    color: var(--text2);
    font-size: 12px;
    overflow-wrap: anywhere;
  }
}
</style>
