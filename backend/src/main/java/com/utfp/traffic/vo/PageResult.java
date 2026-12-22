package com.utfp.traffic.vo;

import com.baomidou.mybatisplus.core.metadata.IPage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * 通用强类型分页视图。
 *
 * <p>JSON 字段名与现有分页接口（{@code AlertController} / {@code StationController} / {@code UserController}）
 * 严格保持一致：{@code records}、{@code total}、{@code page}、{@code size}。</p>
 */
public record PageResult<T>(
        List<T> records,
        long total,
        int page,
        int size
) {
    public PageResult {
        records = records == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(records));
    }

    public static <T> PageResult<T> of(List<T> records, long total, int page, int size) {
        return new PageResult<>(records, total, page, size);
    }

    public static <T> PageResult<T> from(IPage<T> pageData) {
        if (pageData == null) {
            return new PageResult<>(Collections.emptyList(), 0L, 1, 10);
        }
        return new PageResult<>(
                pageData.getRecords(),
                pageData.getTotal(),
                Math.toIntExact(pageData.getCurrent()),
                Math.toIntExact(pageData.getSize())
        );
    }

    public static <S, T> PageResult<T> from(IPage<S> pageData, Function<? super S, ? extends T> mapper) {
        Objects.requireNonNull(mapper, "mapper must not be null");
        if (pageData == null) {
            return new PageResult<>(Collections.emptyList(), 0L, 1, 10);
        }
        List<S> sourceRecords = pageData.getRecords();
        List<T> mapped;
        if (sourceRecords == null || sourceRecords.isEmpty()) {
            mapped = Collections.emptyList();
        } else {
            mapped = new ArrayList<>(sourceRecords.size());
            for (S item : sourceRecords) {
                mapped.add(mapper.apply(item));
            }
        }
        return new PageResult<>(
                mapped,
                pageData.getTotal(),
                Math.toIntExact(pageData.getCurrent()),
                Math.toIntExact(pageData.getSize())
        );
    }
}
