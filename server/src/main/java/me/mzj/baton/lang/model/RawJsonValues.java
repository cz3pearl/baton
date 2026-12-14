package me.mzj.baton.lang.model;

import me.mzj.baton.lang.model.TypePackageReader.RawArray;
import me.mzj.baton.lang.model.TypePackageReader.RawBoolean;
import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import me.mzj.baton.lang.model.TypePackageReader.RawNull;
import me.mzj.baton.lang.model.TypePackageReader.RawNumber;
import me.mzj.baton.lang.model.TypePackageReader.RawObject;
import me.mzj.baton.lang.model.TypePackageReader.RawString;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * {@link RawJsonValue} 的通用严格相等比较：
 * <ul>
 *   <li>对象不计键顺序，键集合必须相同且每个键对应的值严格相等（缺键与 {@code null} 不相等）；</li>
 *   <li>数组比较顺序，长度与同下标元素严格相等；</li>
 *   <li>布尔与数值、字符串互不相等；</li>
 *   <li>数值按 {@link BigDecimal#compareTo(BigDecimal)} 比较数值大小（如 {@code 2} 与 {@code 2.0} 相等）。</li>
 * </ul>
 */
public final class RawJsonValues {

    private RawJsonValues() {
    }

    public static boolean equalsStrict(RawJsonValue a, RawJsonValue b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return switch (a) {
            case RawNull ignored -> b instanceof RawNull;
            case RawBoolean ba -> (b instanceof RawBoolean bb) && ba.value() == bb.value();
            case RawString sa -> (b instanceof RawString sb) && sa.value().equals(sb.value());
            case RawNumber na -> (b instanceof RawNumber nb) && numbersEqual(na.rawText(), nb.rawText());
            case RawArray aa -> {
                if (!(b instanceof RawArray ab)) {
                    yield false;
                }
                List<RawJsonValue> ea = aa.elements();
                List<RawJsonValue> eb = ab.elements();
                if (ea.size() != eb.size()) {
                    yield false;
                }
                for (int i = 0; i < ea.size(); i++) {
                    if (!equalsStrict(ea.get(i), eb.get(i))) {
                        yield false;
                    }
                }
                yield true;
            }
            case RawObject oa -> {
                if (!(b instanceof RawObject ob)) {
                    yield false;
                }
                Map<String, RawJsonValue> fa = oa.fields();
                Map<String, RawJsonValue> fb = ob.fields();
                if (fa.size() != fb.size()) {
                    yield false;
                }
                for (Map.Entry<String, RawJsonValue> entry : fa.entrySet()) {
                    RawJsonValue otherVal = fb.get(entry.getKey());
                    if (otherVal == null || !equalsStrict(entry.getValue(), otherVal)) {
                        yield false;
                    }
                }
                yield true;
            }
        };
    }

    private static boolean numbersEqual(String rawA, String rawB) {
        try {
            return new BigDecimal(rawA).compareTo(new BigDecimal(rawB)) == 0;
        } catch (NumberFormatException ex) {
            // 极端超长指数超出 BigDecimal 32 位 scale 范围时回退为原文比较
            return rawA.equals(rawB);
        }
    }
}
