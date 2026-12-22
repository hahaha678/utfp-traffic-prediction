package com.utfp.traffic.vo.alert;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 预警 AI SSE 推送事件载荷视图（保持与既有事件字段 content / mode / alertId / saved / degraded 100% 兼容）。
 */
public final class AlertSseEventVO {
    private AlertSseEventVO() {}

    public record Meta(String mode) {
        public static Meta from(String mode) {
            return new Meta(mode);
        }
    }

    public record Chunk(String content) {
        public static Chunk from(String content) {
            return new Chunk(content);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Done(Long alertId, Boolean saved, Boolean degraded) {
        public static Done adviceSaved(Long alertId) {
            return new Done(alertId, true, null);
        }

        public static Done adviceDegraded(Long alertId) {
            return new Done(alertId, false, true);
        }

        public static Done chatCompleted(Long alertId) {
            return new Done(alertId, null, null);
        }

        public static Done chatDegraded(Long alertId) {
            return new Done(alertId, null, true);
        }
    }
}
