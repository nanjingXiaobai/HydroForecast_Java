package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import java.util.Collections;
import java.util.Set;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 未部署地图也返回有效空清单，区别于代理错误，不加载 GIS 依赖。 */
@RestController
@Conditional(DisabledThiessenMaps.NoMaps.class)
public class DisabledThiessenMaps {
    public static class NoMaps implements Condition {
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !new ThiessenMapAvailable().matches(context, metadata);
        }
    }

    @GetMapping("/forecast/thiessen/maps")
    public Set<String> maps() {
        return Collections.emptySet();
    }
}
