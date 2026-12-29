package io.github.ransakura.rag.config;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import io.github.ransakura.rag.common.util.TimeUtils;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 自动填充 created_at / updated_at。使用无条件 setValue，避免加载后更新实体时保持旧 updated_at。
 */
@Component
public class MybatisMetaObjectHandler implements MetaObjectHandler {

    @Override
    public void insertFill(MetaObject metaObject) {
        LocalDateTime now = TimeUtils.now();
        this.setFieldValByName("createdAt", now, metaObject);
        this.setFieldValByName("updatedAt", now, metaObject);
    }

    @Override
    public void updateFill(MetaObject metaObject) {
        this.setFieldValByName("updatedAt", TimeUtils.now(), metaObject);
    }
}
