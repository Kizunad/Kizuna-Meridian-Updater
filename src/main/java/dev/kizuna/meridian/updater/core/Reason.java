package dev.kizuna.meridian.updater.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 玩家看得到的一句原因：语言键（省掉 kizuna_meridian_updater. 前缀）加参数。核心层不依赖游戏，不认语言，
 * 所以只交键和参数，由清单页、主菜单提示、服务器命令按玩家的语言翻译。参数是文件名、地址、秒数、系统报错这类不用翻的原文。
 * last.json 里也存这个，换文件进程写、游戏下次启动读。
 */
public record Reason(String key, List<String> args) {
    public static final String PREFIX = "kizuna_meridian_updater.";

    public Reason {
        args = List.copyOf(args);
    }

    public static Reason of(String key, Object... args) {
        var text = new ArrayList<String>(args.length);
        for (Object arg : args) {
            text.add(String.valueOf(arg));
        }
        return new Reason(key, text);
    }

    /** 带键的异常给出它的键；别的（JDK 的 IO 错误等）只能原样当系统报错交出去。 */
    public static Reason from(Throwable failure) {
        if (failure instanceof Carrier carrier) {
            return carrier.reason();
        }
        return of("error.system", failure);
    }

    public String translationKey() {
        return PREFIX + key;
    }

    public Map<String, Object> toJson() {
        var json = new LinkedHashMap<String, Object>();
        json.put("key", key);
        json.put("args", args);
        return json;
    }

    /** 读不出（旧版写的 last.json 没有这一项）返回 null。 */
    public static Reason fromJson(Object value) {
        if (!(value instanceof Map<?, ?> map) || !(map.get("key") instanceof String key)) {
            return null;
        }
        var args = new ArrayList<String>();
        if (map.get("args") instanceof List<?> list) {
            list.forEach(arg -> args.add(String.valueOf(arg)));
        }
        return new Reason(key, args);
    }

    /** 只给日志、测试看。 */
    @Override
    public String toString() {
        return args.isEmpty() ? key : key + " " + args;
    }

    /** 带原因的异常。 */
    public interface Carrier {
        Reason reason();
    }

    /** 带原因的 IO 异常：下载、换文件、排回滚被拒。 */
    public static final class Failure extends java.io.IOException implements Carrier {
        private final Reason reason;

        public Failure(Reason reason) {
            this(reason, null);
        }

        public Failure(Reason reason, Throwable cause) {
            super(reason.toString(), cause);
            this.reason = reason;
        }

        @Override
        public Reason reason() {
            return reason;
        }
    }

    /** 带原因的参数异常：文件名不合法这类。 */
    public static final class Invalid extends IllegalArgumentException implements Carrier {
        private final Reason reason;

        public Invalid(Reason reason) {
            super(reason.toString());
            this.reason = reason;
        }

        @Override
        public Reason reason() {
            return reason;
        }
    }
}
