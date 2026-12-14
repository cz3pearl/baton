package me.mzj.baton.lang.model;

import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RawJsonValues#equalsStrict(RawJsonValue, RawJsonValue)} 的通用严格相等规则单元测试。
 */
class RawJsonValuesTest {

    private static RawJsonValue parse(String json) {
        return TypePackageReader.parseStrictJson(json);
    }

    @Test
    void objectsIgnoreKeyOrderAndNestedKeyOrder() {
        assertThat(RawJsonValues.equalsStrict(
                parse("{\"a\":1,\"b\":{\"x\":true,\"y\":\"文\"}}"),
                parse("{\"b\":{\"y\":\"文\",\"x\":true},\"a\":1}")
        )).isTrue();

        assertThat(RawJsonValues.equalsStrict(
                parse("{}"),
                parse("{}")
        )).isTrue();
    }

    @Test
    void arraysCompareElementOrderAndLength() {
        assertThat(RawJsonValues.equalsStrict(
                parse("[1, \"二\", true, null]"),
                parse("[1, \"二\", true, null]")
        )).isTrue();

        assertThat(RawJsonValues.equalsStrict(
                parse("[1, 2]"),
                parse("[2, 1]")
        )).isFalse();

        assertThat(RawJsonValues.equalsStrict(
                parse("[1, 2]"),
                parse("[1, 2, 3]")
        )).isFalse();
    }

    @Test
    void booleansDoNotEqualNumbersOrStrings() {
        assertThat(RawJsonValues.equalsStrict(parse("true"), parse("true"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("false"), parse("false"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("true"), parse("false"))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("true"), parse("1"))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("false"), parse("0"))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("true"), parse("\"true\""))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("1"), parse("\"1\""))).isFalse();
    }

    @Test
    void numbersCompareByBigDecimalValueIncludingExponentOverflowTokens() {
        assertThat(RawJsonValues.equalsStrict(parse("2"), parse("2.0"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("2"), parse("2e0"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("-0"), parse("0"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("1e400"), parse("1.0e400"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("2"), parse("3"))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("1e400"), parse("2e400"))).isFalse();
    }

    @Test
    void missingKeyDoesNotEqualExplicitNullAndNullReferencesAreHandled() {
        assertThat(RawJsonValues.equalsStrict(parse("null"), parse("null"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("{\"a\":1}"), parse("{\"a\":1,\"b\":null}"))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("{\"a\":null}"), parse("{}"))).isFalse();
        assertThat(RawJsonValues.equalsStrict(parse("{\"a\":null}"), parse("{\"a\":null}"))).isTrue();
        assertThat(RawJsonValues.equalsStrict(null, null)).isTrue();
        assertThat(RawJsonValues.equalsStrict(parse("null"), null)).isFalse();
        assertThat(RawJsonValues.equalsStrict(null, parse("null"))).isFalse();
    }
}
