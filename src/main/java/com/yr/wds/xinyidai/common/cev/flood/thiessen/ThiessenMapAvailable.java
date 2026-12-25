package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.fasterxml.jackson.core.*;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.util.Map;
import java.util.TreeMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** 在 Spring 扫描阶段判断，未部署地图的站点无需加载 GIS 类。 */
public final class ThiessenMapAvailable implements Condition {
    static final Path DIRECTORY = Paths.get("conf/forecast");

    // 只从配置目录建立清单，不用请求参数拼接路径。
    static Map<String, Path> discover(Path directory) {
        Map<String, Path> maps = new TreeMap<>();
        if (!Files.isDirectory(directory)) return maps;
        JsonFactory factory = new JsonFactory();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.json")) {
            for (Path file : files) {
                if (!readable(file)) continue;
                try (JsonParser parser = factory.createParser(file.toFile())) {
                    if (parser.nextToken() != JsonToken.START_OBJECT) continue;
                    while (parser.nextToken() == JsonToken.FIELD_NAME) {
                        String key = parser.getCurrentName();
                        parser.nextToken();
                        if ("type".equals(key)) {
                            if ("FeatureCollection".equals(parser.getText())) {
                                String name = file.getFileName().toString();
                                maps.put(name.substring(0, name.length() - 5), file);
                            }
                            break;
                        }
                        parser.skipChildren();
                    }
                } catch (IOException ignored) {
                    // 无效 JSON 不影响其他地图启动。
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法读取地图目录 " + directory, e);
        }
        return maps;
    }

    static boolean readable(Path file) {
        return Files.isRegularFile(file) && Files.isReadable(file);
    }

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return !discover(DIRECTORY).isEmpty();
    }
}
