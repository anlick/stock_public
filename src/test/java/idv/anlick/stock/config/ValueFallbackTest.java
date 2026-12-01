package idv.anlick.stock.config;

import idv.anlick.stock.service.CheapZone;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.ClassPathResource;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Parameter;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code @Value("${key:備用值}")} 的備用值只在 application.yml 沒有那個鍵時才用到；
 * 數值型的備用值要和 yml 目前的值一致，避免拿掉鍵之後行為悄悄改變。
 * 路徑之類的文字備用值（./reports 對 ${REPORT_DIR:...}）本來就不同，不檢查。
 */
class ValueFallbackTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("^\\$\\{([^:}]+):([^}]*)}$");

    private static Properties yml;

    @BeforeAll
    static void loadYml() {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new ClassPathResource("application.yml"));
        yml = factory.getObject();
    }

    @Test
    void numericFallbacksMatchApplicationYml() throws Exception {
        List<String> mismatches = new ArrayList<>();
        Set<String> checked = new TreeSet<>();
        for (Value value : valueAnnotations()) {
            Matcher m = PLACEHOLDER.matcher(value.value());
            if (!m.matches()) {
                continue;
            }
            String key = m.group(1);
            BigDecimal fallback = number(m.group(2));
            BigDecimal configured = yml.containsKey(key) ? number(String.valueOf(yml.get(key))) : null;
            if (fallback == null || configured == null) {
                continue;
            }
            checked.add(key);
            if (fallback.compareTo(configured) != 0) {
                mismatches.add(key + " 備用值 " + m.group(2) + "，yml 是 " + yml.get(key));
            }
        }

        assertTrue(mismatches.isEmpty(), String.join("\n", mismatches));
        // 確認真的有掃到程式裡的 @Value，而不是空轉
        assertTrue(checked.containsAll(List.of("stock.portfolio-signal.stop-atr",
                "stock.portfolio-signal.take-profit-atr", "stock.cheap-zone.min-conditions")), checked.toString());
    }

    @Test
    void cheapZoneDefaultRulesMatchApplicationYml() {
        CheapZone.Rules rules = CheapZone.Rules.DEFAULT;
        assertEquals(0, number(ymlValue("stock.cheap-zone.below-ma20-atr")).compareTo(rules.belowMa20Atr()));
        assertEquals(0, number(ymlValue("stock.cheap-zone.rsi-max")).compareTo(BigDecimal.valueOf(rules.rsiMax())));
        assertEquals(0, number(ymlValue("stock.cheap-zone.year-position-max")).compareTo(rules.yearPositionMax()));
        assertEquals(Integer.parseInt(ymlValue("stock.cheap-zone.min-conditions")), rules.minConditions());
        assertEquals(Integer.parseInt(ymlValue("stock.cheap-zone.reentry-days")), rules.reentryDays());
    }

    /** 專案內所有類別的建構子參數、方法參數（含 @Bean 方法）與欄位上的 @Value。 */
    private static List<Value> valueAnnotations() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter((reader, factory) -> true);
        List<Value> values = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("idv.anlick.stock")) {
            Class<?> type = Class.forName(definition.getBeanClassName(), false,
                    ValueFallbackTest.class.getClassLoader());
            Stream.concat(Stream.of(type.getDeclaredConstructors()), Stream.of(type.getDeclaredMethods()))
                    .map(Executable::getParameters)
                    .flatMap(Arrays::stream)
                    .map((Parameter p) -> p.getAnnotation(Value.class))
                    .filter(Objects::nonNull)
                    .forEach(values::add);
            for (Field field : type.getDeclaredFields()) {
                Value v = field.getAnnotation(Value.class);
                if (v != null) {
                    values.add(v);
                }
            }
        }
        return values;
    }

    private static String ymlValue(String key) {
        assertTrue(yml.containsKey(key), "application.yml 缺少 " + key);
        return String.valueOf(yml.get(key));
    }

    private static BigDecimal number(String text) {
        try {
            return new BigDecimal(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
