/**
 * 响应视图对象（VO）根包。
 *
 * <h2>设计规范</h2>
 * <ul>
 *   <li>统一采用 Java 21 {@code record} 定义强类型响应视图，替代手拼 {@code Map<String, Object>}，提升 OpenAPI/Swagger 文档可读性与类型安全。</li>
 *   <li>对象装配采用简洁的静态 {@code from(...)} 工厂方法，不引入 MapStruct 等重型编译期注解处理器。</li>
 *   <li>按业务领域划分子包：{@code prediction}、{@code station}、{@code report}、{@code alert}、{@code user}、{@code dashboard}、{@code system}、{@code ingest}。</li>
 *   <li>通用标准分页响应请使用 {@link com.utfp.traffic.vo.PageResult}，其 JSON 契约（{@code records}/{@code total}/{@code page}/{@code size}）与现有分页接口完全兼容。</li>
 * </ul>
 */
package com.utfp.traffic.vo;
