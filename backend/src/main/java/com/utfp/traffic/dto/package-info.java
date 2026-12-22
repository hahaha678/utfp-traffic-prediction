/**
 * 请求参数传输对象（DTO）根包。
 *
 * <h2>设计规范</h2>
 * <ul>
 *   <li>统一采用 Java 21 {@code record} 定义不可变请求模型，配合 Jakarta Bean Validation 注解（{@code @NotNull}、{@code @NotBlank}、{@code @Min}、{@code @Max} 等）进行边界校验。</li>
 *   <li>如需将 DTO 转换为领域实体或内部参数对象，使用简洁的静态 {@code from(...)} 工厂方法或实例转换方法，不引入 MapStruct 等重型编译期注解处理器。</li>
 *   <li>按业务领域划分子包：{@code prediction}、{@code station}、{@code report}、{@code alert}、{@code user}、{@code dashboard}、{@code system}。</li>
 * </ul>
 */
package com.utfp.traffic.dto;
