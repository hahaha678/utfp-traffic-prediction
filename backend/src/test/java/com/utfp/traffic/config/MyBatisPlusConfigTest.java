package com.utfp.traffic.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MyBatisPlusConfigTest {

    @Test
    void registersMysqlPaginationInnerInterceptor() {
        MyBatisPlusConfig config = new MyBatisPlusConfig();
        MybatisPlusInterceptor interceptor = config.mybatisPlusInterceptor();

        assertNotNull(interceptor);
        List<InnerInterceptor> innerInterceptors = interceptor.getInterceptors();
        assertNotNull(innerInterceptors);

        PaginationInnerInterceptor pagination = innerInterceptors.stream()
                .filter(PaginationInnerInterceptor.class::isInstance)
                .map(PaginationInnerInterceptor.class::cast)
                .findFirst()
                .orElse(null);

        assertNotNull(pagination, "MybatisPlusInterceptor 应注册 PaginationInnerInterceptor");
        assertEquals(DbType.MYSQL, pagination.getDbType(), "分页插件方言应为 DbType.MYSQL");
    }
}
