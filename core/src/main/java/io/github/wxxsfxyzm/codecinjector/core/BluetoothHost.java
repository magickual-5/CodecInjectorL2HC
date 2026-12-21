package io.github.wxxsfxyzm.codecinjector.core;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Handler;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What a codec feature gets in the Bluetooth process: the application context, a main-thread
 * handler, the A2DP service, and A2DP connection / codec callbacks.
 * <p>
 * The A2DP connection and codec broadcasts are not delivered to receivers registered in the
 * Bluetooth process itself, so A2dpService's own callbacks are hooked once here.
 */
public final class BluetoothHost {
    /** A2DP connection state from the native stack (BluetoothProfile.STATE_*), before it is handled. */
    public interface ConnectionListener {
        void onConnectionState(BluetoothDevice device, int state);
    }

    /** Codec configuration of a device, after the service handled it. */
    public interface CodecListener {
        void onCodecConfig(BluetoothDevice device, BluetoothCodecStatus status);
    }

    private static final String TAG = "CodecInjector";
    public final XposedInterface xposed;
    public final Context context;
    public final Handler handler;
    public final ClassLoader classLoader;
    private final List<CodecInfo> codecs;
    private final List<ConnectionListener> connectionListeners = new CopyOnWriteArrayList<>();
    private final List<CodecListener> codecListeners = new CopyOnWriteArrayList<>();

    BluetoothHost(XposedInterface xposed, Context context, Handler handler, ClassLoader classLoader,
            List<CodecInfo> codecs) {
        this.xposed = xposed;
        this.context = context;
        this.handler = handler;
        this.classLoader = classLoader;
        this.codecs = codecs;
        installCallbacks();
    }

    public void addConnectionListener(ConnectionListener listener) {
        connectionListeners.add(listener);
    }

    public void addCodecListener(CodecListener listener) {
        codecListeners.add(listener);
    }


    public Object a2dpService() throws ReflectiveOperationException {
        Class<?> adapterClass = Class.forName("com.android.bluetooth.btservice.AdapterService", false,
                classLoader);
        Object adapter = adapterClass.getMethod("deprecatedGetAdapterService").invoke(null);
        Optional<?> a2dp = (Optional<?>) adapterClass.getMethod("getA2dpService").invoke(adapter);
        return a2dp.orElseThrow();
    }

    public BluetoothDevice activeDevice() throws ReflectiveOperationException {
        Object service = a2dpService();
        Method method = service.getClass().getDeclaredMethod("getActiveDevice");
        method.setAccessible(true);
        return (BluetoothDevice) method.invoke(service);
    }

    public BluetoothCodecStatus codecStatus(BluetoothDevice device) throws ReflectiveOperationException {
        Object service = a2dpService();
        Method method = service.getClass().getDeclaredMethod("getCodecStatus", BluetoothDevice.class);
        method.setAccessible(true);
        return (BluetoothCodecStatus) method.invoke(service, device);
    }

    public void setCodecConfigPreference(BluetoothDevice device, BluetoothCodecConfig config)
            throws ReflectiveOperationException {
        Object service = a2dpService();
        Method method = service.getClass().getDeclaredMethod("setCodecConfigPreference",
                BluetoothDevice.class, BluetoothCodecConfig.class);
        method.setAccessible(true);
        method.invoke(service, device, config);
    }

    /**
     * 动态解析 A2dpService 上的单参数 A2DP 连接方法（connect / disconnect）。
     *
     * 不硬编码方法名：ROM 可能在 AOSP 基础上重命名这些方法（与本项目其它 hook
     * 改用 DexKit 特征定位的动机相同）。按签名特征查找——返回 void、恰好一个
     * BluetoothDevice 参数、方法名精确等于 wanted（connect/disconnect）。
     * 先试精确签名（绝大多数 ROM 命中、零歧义），失败再遍历类继承树做特征匹配。
     * 结果按类名缓存，解析失败返回 null，由调用方记日志且不动作。
     */
    private static boolean isConnectReturn(Method m) {
        Class<?> r = m.getReturnType();
        return r == void.class || r == boolean.class;
    }

    private Method resolveA2dpConnectMethod(Object service, String wanted) {
        Class<?> cls = service.getClass();
        // 精确签名优先。AOSP A2dpService.connect/disconnect 返回 boolean，
        // 不是 void —— 旧代码要求 void 导致方法明明存在却被跳过（重连静默失败）。
        try {
            Method exact = cls.getDeclaredMethod(wanted, BluetoothDevice.class);
            if (isConnectReturn(exact)) {
                exact.setAccessible(true);
                return exact;
            }
        } catch (NoSuchMethodException ignored) {
            // 落到特征匹配。
        }
        // 特征匹配：方法名精确、单参 BluetoothDevice、返回 void 或 boolean。
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(wanted)) continue;
                if (!isConnectReturn(m)) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 1 || params[0] != BluetoothDevice.class) continue;
                m.setAccessible(true);
                Log.w(TAG, "stage=a2dp_method event=resolved name=" + wanted
                        + " owner=" + c.getName() + " ret=" + m.getReturnType().getSimpleName());
                return m;
            }
        }
        // 找不到时把类上所有方法打出来，便于定位 ROM 把连接方法改成了什么名字。
        StringBuilder all = new StringBuilder();
        for (Class<?> k = cls; k != null; k = k.getSuperclass()) {
            all.append('[').append(k.getSimpleName()).append(':');
            for (Method m : k.getDeclaredMethods()) all.append(' ').append(m.getName());
            all.append(']');
        }
        Log.w(TAG, "stage=a2dp_method event=not_found name=" + wanted
                + " methods=" + all);
        return null;
    }

    /**
     * 断开指定设备的 A2DP 连接。只在用户显式切采样率、且该设备是 L2HC 当前
     * active device 时由调用方触发。方法动态解析，找不到时抛异常，
     * 调用方会记日志，不会误伤其它设备。
     */
    public void disconnectA2dp(BluetoothDevice device) throws ReflectiveOperationException {
        Object service = a2dpService();
        Method method = resolveA2dpConnectMethod(service, "disconnect");
        if (method == null) throw new NoSuchMethodException("A2dpService.disconnect(BluetoothDevice)");
        method.invoke(service, device);
    }

    /** 回连指定设备的 A2DP 连接（方法动态解析）。 */
    public void connectA2dp(BluetoothDevice device) throws ReflectiveOperationException {
        Object service = a2dpService();
        Method method = resolveA2dpConnectMethod(service, "connect");
        if (method == null) throw new NoSuchMethodException("A2dpService.connect(BluetoothDevice)");
        method.invoke(service, device);
    }

    /**
     * A2DP 是否真的在播放（A2dpService.isA2dpPlaying）。只用它判断「切 codec 后流有没有
     * 跟着恢复」：切之前为 true、切之后变成 false，说明 reconfig 后写路径没有恢复。
     * ROM 没有该方法或反射失败时返回 null（未知），调用方不做「冻结」判定。
     */
    public Boolean a2dpPlaying(BluetoothDevice device) {
        if (device == null) return null;
        try {
            Object service = a2dpService();
            Method method = null;
            for (Class<?> c = service.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    method = c.getDeclaredMethod("isA2dpPlaying", BluetoothDevice.class);
                    break;
                } catch (NoSuchMethodException ignored) {
                    // 继续沿父类查找。
                }
            }
            if (method == null) return null;
            method.setAccessible(true);
            Object result = method.invoke(service, device);
            return result instanceof Boolean ? (Boolean) result : null;
        } catch (Throwable error) {
            return null;
        }
    }

    /** 一次性诊断：列出 A2dpService 类及父类上所有含 connect 的方法，便于确认 API。 */
    public String describeA2dpMethods() {
        try {
            Object service = a2dpService();
            if (service == null) return "describe_error=null_service";
            StringBuilder sb = new StringBuilder(service.getClass().getName()).append(':');
            for (Class<?> c = service.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    String n = m.getName();
                    if (n.toLowerCase().contains("connect")) {
                        sb.append(' ').append(c.getSimpleName()).append('.').append(n).append('(');
                        Class<?>[] p = m.getParameterTypes();
                        for (int i = 0; i < p.length; i++) {
                            if (i > 0) sb.append(',');
                            sb.append(p[i].getSimpleName());
                        }
                        sb.append(')');
                    }
                }
            }
            return sb.toString();
        } catch (Throwable error) {
            return "describe_error=" + error;
        }
    }

    /**
     * 以 selectable 里的配置为底稿，重建一份带指定采样率的 codec 偏好。
     *
     * 两处关键点：
     *
     * 1. 必须显式补上 codecType。BluetoothCodecConfig.Builder 的
     *    setExtendedCodecType() 只填 extended 字段，codecType 字段仍是
     *    CODEC_TYPE_DISABLED；而 A2dpService.setCodecConfigPreference() 落盘时
     *    只取 getCodecType()。于是 MIUI 收到的是「codec 未启用」，这条链路的
     *    A2DP 输出设备不会上报给 policy —— 连了耳机却从扬声器出声，栈也不
     *    会建立 AVDTP 源流，vendor 编码器拿不到 PCM。
     *
     * 2. priority 取 max(CODEC_PRIORITY_HIGHEST, 槽位自身优先级)。标准 codec
     *    用 HIGHEST 就够；vendor codec 必须用槽位自己的值（L2HC 是 1200000）——
     *    写成 HIGHEST(1000000) 会让栈改走 offload 选择路径，我们的 vendor 编码器
     *    收不到 PCM，音频退化成普通 AAC。
     */
    public static BluetoothCodecConfig codecConfig(BluetoothCodecConfig source, int sampleRate)
            throws ReflectiveOperationException {
        int priority = Math.max(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST,
                source.getCodecPriority());
        return codecConfig(source, sampleRate, priority);
    }

    /**
     * 显式指定优先级的偏好配置。用于把标准 codec（AAC）切上来时压过注入的 L2HC
     * 槽位优先级 1200000：否则 setCodecConfigPreference 只会把 AAC 写成
     * HIGHEST(1000000)，栈仍按 1200000 选回 L2HC（真机日志：
     * l2hc_codec switch target=AAC ... reached=false codec=L2HC）。
     */
    public static BluetoothCodecConfig codecConfig(BluetoothCodecConfig source, int sampleRate,
            int priority) throws ReflectiveOperationException {
        BluetoothCodecConfig.Builder builder = new BluetoothCodecConfig.Builder()
                .setExtendedCodecType(source.getExtendedCodecType())
                .setCodecPriority(priority)
                .setSampleRate(sampleRate)
                .setBitsPerSample(source.getBitsPerSample())
                .setChannelMode(source.getChannelMode());
        Method setCodecType = BluetoothCodecConfig.Builder.class.getMethod("setCodecType", int.class);
        setCodecType.invoke(builder, source.getCodecType());
        return builder.build();
    }

    /** Selects the selectable codec with this stack index for the active device. */
    public void selectCodec(int index) throws ReflectiveOperationException {
        selectCodec(activeDevice(), index);
    }

    /** 为指定设备选中具有该栈索引的 selectable codec。 */
    public void selectCodec(BluetoothDevice device, int index) throws ReflectiveOperationException {
        BluetoothCodecStatus status = codecStatus(device);
        BluetoothCodecConfig selected = null;
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (candidate.getCodecType() == index) {
                selected = candidate;
                break;
            }
        }
        if (selected == null) throw new IllegalStateException("codec_not_selectable");
        setCodecConfigPreference(device, codecConfig(selected, selected.getSampleRate()));
        Log.w(TAG, "stage=codec_select requested=" + index);
    }

    private void installCallbacks() {
        try {
            Class<?> service = Class.forName("com.android.bluetooth.a2dp.A2dpService", false,
                    classLoader);
            Method connection = service.getDeclaredMethod("onConnectionStateChangedFromNative",
                    BluetoothDevice.class, int.class, int.class);
            Method codec = service.getDeclaredMethod("codecConfigUpdated",
                    BluetoothDevice.class, BluetoothCodecStatus.class, boolean.class);
            xposed.hook(connection).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                        int state = (Integer) chain.getArg(1);
                        if (device != null) {
                            for (ConnectionListener listener : connectionListeners) {
                                listener.onConnectionState(device, state);
                            }
                        }
                        return chain.proceed();
                    });
            xposed.hook(codec).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                        BluetoothCodecStatus status = (BluetoothCodecStatus) chain.getArg(1);
                        Object result = chain.proceed();
                        if (device != null && status != null) {
                            for (CodecListener listener : codecListeners) {
                                listener.onCodecConfig(device, status);
                            }
                        }
                        return result;
                    });
            Log.w(TAG, "stage=a2dp_callbacks installed=1");
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=a2dp_callbacks error=" + error.getClass().getSimpleName());
        }
    }
}
