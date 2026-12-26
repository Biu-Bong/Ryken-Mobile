package cn.rkmetter.mobile

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * 型号识别与 USB 描述符解析的纯 Kotlin 规则。
 *
 * 不依赖 Android API，供 RykenUsb / RykenBle 共用，也便于在 JVM 上直接跑回归测试。
 */
internal object ModelRules {
    const val MODEL_X3 = "RKX3"
    const val MODEL_PRO = "RKX3Pro"
    const val MODEL_SE = "RKX3SE"

    /** 明确写进 USB productName / 广播名的 SE 标记（如 RK-X3SE / RKX3SE / RK-X3 SE）。 */
    fun descriptorModel(productName: String?): String {
        val normalized = (productName ?: "").uppercase(Locale.US).filter { it.isLetterOrDigit() }
        return if (normalized.contains("X3SE")) MODEL_SE else ""
    }

    /** 四个 SN 字节是否全 0。全 0 是无效 SN，不能当 BCD 有效值，也不能参与 SE 判定。 */
    fun isAllZeroSn(sn: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 4 > sn.size) return false
        for (i in offset until offset + 4) {
            if ((sn[i].toInt() and 0xFF) != 0) return false
        }
        return true
    }

    /** 四个 SN 字节是否都是合法 BCD（每个半字节 0..9）。 */
    fun isBcdSn(sn: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 4 > sn.size) return false
        for (i in offset until offset + 4) {
            val v = sn[i].toInt() and 0xFF
            if ((v shr 4) > 9 || (v and 0x0F) > 9) return false
        }
        return true
    }

    /** SE 专属 U1 固件段（V1.01–V1.19，除 V1.02）。保持既有范围，不再扩大。 */
    fun isSeFirmwareSegment(fwVersion: String): Boolean {
        val v = fwVersion.removePrefix("V").replace(".", "").toIntOrNull() ?: return false
        val maj = v / 100
        val min = v % 100
        return maj == 1 && min in 1..19 && min != 2
    }

    /**
     * 解析 USB 字符串描述符（UTF-16LE）。
     *
     * 严格校验：
     *  - 实际读到的长度 len 至少 4，且不超过缓冲区大小；
     *  - bLength 在 4..255 且不超过 len；
     *  - bDescriptorType == 0x03（STRING）；
     *  - payload 长度为偶数且 > 0；
     *  - UTF-16LE 严格解码（不合法代理对/字节序列返回 null），不含 NUL/控制字符；
     *  - 解码结果非空、长度不超过 126。
     */
    fun decodeUsbStringDescriptor(desc: ByteArray, len: Int): String? {
        if (len < 4 || len > desc.size) return null
        val bLength = desc[0].toInt() and 0xFF
        if (bLength < 4 || bLength > len || bLength > 255) return null
        if ((desc[1].toInt() and 0xFF) != 0x03) return null
        val payload = bLength - 2
        if (payload <= 0 || (payload and 1) != 0) return null
        val decoder = Charsets.UTF_16LE.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val s = try {
            decoder.decode(ByteBuffer.wrap(desc, 2, payload)).toString()
        } catch (_: Exception) {
            return null
        }
        if (s.isEmpty() || s.length > 126) return null
        if (s.any { it == '\u0000' || it.isISOControl() }) return null
        return s.trim().takeIf { it.isNotEmpty() }
    }
}
