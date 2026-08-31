package com.deepseek.crypto;

/**
 * 封装 librscrypto.so 的 JNI 调用（DeepSeek PoW DeepSeekHashV1）。
 * 对应 .so 导出符号:
 *   Java_com_deepseek_crypto_PowCalculator_nativeCalculateDeepSeekHashV1Pow(String,String,long)->long
 */
public final class PowCalculator {
    static {
        System.loadLibrary("rscrypto");
    }

    private static final PowCalculator INSTANCE = new PowCalculator();

    public static PowCalculator get() { return INSTANCE; }

    private PowCalculator() {}

    private native long nativeCalculateDeepSeekHashV1Pow(String a, String b, long seed);

    /** 与 app 内 Kotlin PowCalculator.a(seed,a,b) 等价。返回 PoW answer。 */
    public long a(long seed, String a, String b) {
        return nativeCalculateDeepSeekHashV1Pow(a, b, seed);
    }
}
