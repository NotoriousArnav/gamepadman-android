package com.gamepadman.core

import kotlin.math.roundToInt

/**
 * XPAD: right stick on Rx/Ry, triggers on Z/Rz. With Microsoft VID/PID Android picks the stock
 * Vendor_045e_Product_028e/02ea.kl key layouts, exactly like a real wired Xbox 360/One pad.
 * STANDARD: right stick on Z/Rz, triggers on Brake/Accelerator. Works with Android's Generic.kl
 * and with PCs/TVs when used over Bluetooth.
 */
enum class DescriptorStyle { XPAD, STANDARD }

enum class Identity(
    val label: String,
    val deviceName: String,
    val vendor: Int,
    val product: Int,
    val version: Int,
    val style: DescriptorStyle,
) {
    XBOX_360("Xbox 360 Controller", "Microsoft X-Box 360 pad", 0x045E, 0x028E, 0x0114, DescriptorStyle.XPAD),
    XBOX_ONE("Xbox One Controller", "Microsoft X-Box One S pad", 0x045E, 0x02EA, 0x0408, DescriptorStyle.XPAD),
    GENERIC("Generic HID Gamepad", "GamepadMan Virtual Gamepad", 0x1209, 0x5042, 0x0100, DescriptorStyle.STANDARD);

    companion object {
        fun of(name: String?): Identity = entries.firstOrNull { it.name == name } ?: XBOX_360
    }
}

object HidReports {
    /** Report payload length (without report id). */
    const val LEN = 13

    const val BT_REPORT_ID = 1

    /** Xbox One S Bluetooth input report: report id + 16 bytes. */
    const val XBOX_BLE_LEN = 17
    const val XBOX_BLE_REPORT_ID = 1
    const val XBOX_RUMBLE_REPORT_ID = 3

    /**
     * Xbox One Wireless Bluetooth descriptor (045E:0B13). SDL parses this on Linux and uses the
     * usages below for the standard gamepad mapping; its output report is what games write when
     * they request rumble, so the phone can vibrate even through a BLE HID connection.
     */
    fun xboxBleDescriptor(): ByteArray {
        val d = ArrayList<Int>(160)
        fun add(vararg b: Int) { b.forEach { d.add(it) } }
        add(0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0x85, 0x01) // Game Pad, report ID 1
        add(0x09, 0x01, 0xA1, 0x00)                          // Pointer collection
        add(0x09, 0x30, 0x09, 0x31)                          // X, Y (left stick)
        add(0x15, 0x00, 0x27, 0xFF, 0xFF, 0x00, 0x00)        // 0..65535
        add(0x95, 0x02, 0x75, 0x10, 0x81, 0x02)
        add(0xC0)
        add(0x09, 0x01, 0xA1, 0x00)                          // Pointer collection
        add(0x09, 0x32, 0x09, 0x35)                          // Z, Rz (right stick)
        add(0x15, 0x00, 0x27, 0xFF, 0xFF, 0x00, 0x00)
        add(0x95, 0x02, 0x75, 0x10, 0x81, 0x02)
        add(0xC0)
        add(0x05, 0x02, 0x09, 0xC5, 0x15, 0x00, 0x26, 0xFF, 0x03) // Brake (LT), 10-bit
        add(0x95, 0x01, 0x75, 0x0A, 0x81, 0x02)
        add(0x15, 0x00, 0x25, 0x00, 0x75, 0x06, 0x95, 0x01, 0x81, 0x03)
        add(0x09, 0xC4, 0x15, 0x00, 0x26, 0xFF, 0x03)             // Accelerator (RT), 10-bit
        add(0x95, 0x01, 0x75, 0x0A, 0x81, 0x02)
        add(0x15, 0x00, 0x25, 0x00, 0x75, 0x06, 0x95, 0x01, 0x81, 0x03)
        add(0x05, 0x01, 0x09, 0x39, 0x15, 0x01, 0x25, 0x08)       // Hat 1..8, 0 = centred
        add(0x35, 0x00, 0x46, 0x3B, 0x01, 0x66, 0x14, 0x00)
        add(0x75, 0x04, 0x95, 0x01, 0x81, 0x42)
        add(0x75, 0x04, 0x95, 0x01, 0x15, 0x00, 0x25, 0x00, 0x35, 0x00, 0x45, 0x00, 0x65, 0x00, 0x81, 0x03)
        add(0x05, 0x09, 0x19, 0x01, 0x29, 0x0F, 0x15, 0x00, 0x25, 0x01) // Buttons 1..15
        add(0x75, 0x01, 0x95, 0x0F, 0x81, 0x02)
        add(0x15, 0x00, 0x25, 0x00, 0x75, 0x01, 0x95, 0x01, 0x81, 0x03)
        add(0x05, 0x0C, 0x0A, 0xB2, 0x00, 0x15, 0x00, 0x25, 0x01)      // Consumer: AC Home
        add(0x95, 0x01, 0x75, 0x01, 0x81, 0x02)
        add(0x15, 0x00, 0x25, 0x00, 0x75, 0x07, 0x95, 0x01, 0x81, 0x03)
        add(0x05, 0x0F, 0x09, 0x21, 0x85, 0x03, 0xA1, 0x02)           // PID output, report ID 3
        add(0x09, 0x97, 0x15, 0x00, 0x25, 0x01, 0x75, 0x04, 0x95, 0x01, 0x91, 0x02)
        add(0x15, 0x00, 0x25, 0x00, 0x75, 0x04, 0x95, 0x01, 0x91, 0x03)
        add(0x09, 0x70, 0x15, 0x00, 0x25, 0x64, 0x75, 0x08, 0x95, 0x04, 0x91, 0x02)
        add(0x09, 0x50, 0x66, 0x01, 0x10, 0x55, 0x0E, 0x15, 0x00, 0x26, 0xFF, 0x00)
        add(0x75, 0x08, 0x95, 0x01, 0x91, 0x02)
        add(0x09, 0xA7, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x01, 0x91, 0x02)
        add(0x65, 0x00, 0x55, 0x00, 0x09, 0x7C, 0x15, 0x00, 0x26, 0xFF, 0x00)
        add(0x75, 0x08, 0x95, 0x01, 0x91, 0x02)
        add(0xC0, 0xC0)
        return ByteArray(d.size) { d[it].toByte() }
    }

    /** Decoded rumble magnitudes (0..100) from an Xbox output report. */
    data class Rumble(val leftTrigger: Int, val rightTrigger: Int, val strong: Int, val weak: Int) {
        val intensity: Int get() = maxOf(leftTrigger, rightTrigger, strong, weak)
    }

    /**
     * Handles both the compact Bluetooth report (ID 3) and the GIP packet (ID 9) that SDL uses
     * when the host does not consider the device Bluetooth.
     */
    fun decodeXboxRumble(value: ByteArray?): Rumble? {
        val v = value ?: return null
        if (v.isEmpty()) return null
        return when (v[0].toInt() and 0xFF) {
            XBOX_RUMBLE_REPORT_ID -> if (v.size >= 6) {
                Rumble(v[2].u(), v[3].u(), v[4].u(), v[5].u())
            } else null
            0x09 -> if (v.size >= 13) {
                Rumble(v[9].u(), v[10].u(), v[11].u(), v[12].u())
            } else null
            else -> null
        }
    }

    private fun Byte.u(): Int = toInt() and 0xFF

    fun descriptor(style: DescriptorStyle, reportId: Int = 0): ByteArray {
        val d = ArrayList<Int>(128)
        fun add(vararg b: Int) { b.forEach { d.add(it) } }
        add(0x05, 0x01)             // Usage Page (Generic Desktop)
        add(0x09, 0x05)             // Usage (Game Pad)
        add(0xA1, 0x01)             // Collection (Application)
        if (reportId != 0) add(0x85, reportId) //   Report ID
        add(0x09, 0x01)             //   Usage (Pointer)
        add(0xA1, 0x00)             //   Collection (Physical)
        add(0x09, 0x30, 0x09, 0x31) //     X, Y  (left stick)
        if (style == DescriptorStyle.XPAD) add(0x09, 0x33, 0x09, 0x34) // Rx, Ry
        else add(0x09, 0x32, 0x09, 0x35)                                // Z, Rz
        add(0x16, 0x01, 0x80)       //     Logical Min (-32767)
        add(0x26, 0xFF, 0x7F)       //     Logical Max (32767)
        add(0x75, 0x10, 0x95, 0x04) //     Report Size 16, Count 4
        add(0x81, 0x02)             //     Input (Data,Var,Abs)
        add(0xC0)                   //   End Collection
        if (style == DescriptorStyle.XPAD) {
            add(0x05, 0x01, 0x09, 0x32, 0x09, 0x35) // Z (LT), Rz (RT)
        } else {
            add(0x05, 0x02, 0x09, 0xC5, 0x09, 0xC4) // Simulation: Brake (LT), Accelerator (RT)
        }
        add(0x15, 0x00, 0x26, 0xFF, 0x00)    // Logical 0..255
        add(0x75, 0x08, 0x95, 0x02, 0x81, 0x02)
        add(0x05, 0x01, 0x09, 0x39)          // Hat switch
        add(0x15, 0x00, 0x25, 0x07)          // Logical 0..7
        add(0x35, 0x00, 0x46, 0x3B, 0x01)    // Physical 0..315
        add(0x65, 0x14)                      // Unit (degrees)
        add(0x75, 0x04, 0x95, 0x01, 0x81, 0x42) // Input (Data,Var,Abs,Null)
        add(0x65, 0x00, 0x45, 0x00)          // Unit none, Physical Max 0
        add(0x75, 0x04, 0x95, 0x01, 0x81, 0x03) // 4 bit padding
        add(0x05, 0x09, 0x19, 0x01, 0x29, 0x0F) // Buttons 1..15
        add(0x15, 0x00, 0x25, 0x01)
        add(0x75, 0x01, 0x95, 0x0F, 0x81, 0x02)
        add(0x75, 0x01, 0x95, 0x01, 0x81, 0x03) // 1 bit padding
        add(0xC0)                           // End Collection
        return ByteArray(d.size) { d[it].toByte() }
    }

    private fun axis(v: Float): Int = (v.coerceIn(-1f, 1f) * 32767f).roundToInt()
    private fun trig(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).roundToInt()

    fun hat(dpad: Int): Int {
        val up = dpad and Dpad.UP != 0
        val down = dpad and Dpad.DOWN != 0
        val left = dpad and Dpad.LEFT != 0
        val right = dpad and Dpad.RIGHT != 0
        return when {
            up && right -> 1
            down && right -> 3
            down && left -> 5
            up && left -> 7
            up -> 0
            right -> 2
            down -> 4
            left -> 6
            else -> 8 // null state = centered
        }
    }

    /** Encodes the state into [out] (at least [LEN] bytes, little endian). */
    fun encode(s: PadState, out: ByteArray) {
        fun put16(i: Int, v: Int) {
            out[i] = (v and 0xFF).toByte(); out[i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        put16(0, axis(s.lx))
        put16(2, axis(s.ly))
        put16(4, axis(s.rx))
        put16(6, axis(s.ry))
        out[8] = trig(s.lt).toByte()
        out[9] = trig(s.rt).toByte()
        out[10] = (hat(s.dpad) and 0x0F).toByte()
        put16(11, s.buttons and 0x7FFF)
    }

    /** Xbox hat values: 1..8 clockwise from up, 0 = centred. */
    private fun xboxHat(dpad: Int): Int {
        val up = dpad and Dpad.UP != 0
        val down = dpad and Dpad.DOWN != 0
        val left = dpad and Dpad.LEFT != 0
        val right = dpad and Dpad.RIGHT != 0
        return when {
            up && right -> 2
            down && right -> 4
            down && left -> 6
            up && left -> 8
            up -> 1
            right -> 3
            down -> 5
            left -> 7
            else -> 0
        }
    }

    /** Encodes a 17-byte Xbox One Bluetooth input report (including report ID). */
    fun encodeXboxBle(s: PadState, out: ByteArray) {
        fun put16(i: Int, v: Int) {
            out[i] = (v and 0xFF).toByte(); out[i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        out[0] = XBOX_BLE_REPORT_ID.toByte()
        put16(1, axis(s.lx) + 32768)
        put16(3, axis(s.ly) + 32768)
        put16(5, axis(s.rx) + 32768)
        put16(7, axis(s.ry) + 32768)
        put16(9, (trig(s.lt) * 1023 / 255))
        put16(11, (trig(s.rt) * 1023 / 255))
        out[13] = xboxHat(s.dpad).toByte()
        put16(14, s.buttons and 0x7FFF)
        out[16] = 0 // Separate Consumer "Home" bit; guide is already bit 12 above.
    }
}
