package io.ecochain.weaver.examples.catalog;

/**
 * 合成目录报价，不是真实商品数据
 *
 * @param sku 目录编码
 * @param name 展示名称
 * @param priceCents 价格，单位是分
 */
public record Quote(String sku, String name, int priceCents) {
}
