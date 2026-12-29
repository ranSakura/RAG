package io.github.ransakura.rag.common.util;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/**
 * 项目统一使用 Asia/Shanghai 作为业务时间展示时区；数据库 DATETIME(6) 中保存本地时间。
 */
public final class TimeUtils {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private TimeUtils() {
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }

    public static OffsetDateTime toOffset(LocalDateTime time) {
        return time == null ? null : time.atZone(ZONE).toOffsetDateTime();
    }
}
