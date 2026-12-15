// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Driver for the MT76 chip in the Xbox Wireless Adapter: firmware load, radio and channel setup,
 * beacon, and the commands for associating, pairing and keying controllers.
 *
 * Based on xone's transport/mt76.c (https://github.com/dlundqvist/xone), GPL-2.0-or-later:
 *   Copyright (C) 2021-2024 Severin von Wnuck-Lipinski <severinvonw@outlook.de> and contributors
 * which is based on code from the open source mt76 driver:
 *   Copyright (C) Felix Fietkau <nbd@nbd.name>
 *   Copyright (C) Lorenzo Bianconi <lorenzo.bianconi83@gmail.com>
 *   Copyright (C) Stanislaw Gruszka <stf_xl@wp.pl>
 *
 * Not ported (not needed for gamepads in RMX): suspend/resume of the radio (wake-on-wireless),
 * the chip ID debug read, the override_mac module parameter and the counterfeit-MAC warning.
 */
package io.github.guitar24t.rmx.xbox.transport

import android.util.Log
import io.github.guitar24t.rmx.xbox.XboxLog
import io.github.guitar24t.rmx.xbox.UsbLink
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A radio channel the adapter can use, with its transmit power read from the EFUSE. */
internal class Mt76Channel(
    val index: Int,
    val band: Int,
    val bandwidth: Int,
    val group: Int,
    var scan: Boolean,
    var power: Int,
) {
    fun copy() = Mt76Channel(index, band, bandwidth, group, scan, power)
}

/**
 * The MT76 chip behind a [UsbLink]. Register access uses vendor control transfers; MCU commands
 * and 802.11 frames go out on [EP_OUT]. Command responses arrive on [EP_IN_CMD] and must be fed
 * to [handleResponse] by whoever reads that endpoint (the [Dongle]).
 *
 * Methods block and throw [Mt76Exception] (an IOException) on failure. Register writes, like in
 * the original driver, only log failures.
 */
internal class Mt76Radio(private val usb: UsbLink) {
    /** The adapter's MAC address (and BSSID), valid after [initRadio]. */
    val address = ByteArray(ETH_ALEN)

    val channels: Array<Mt76Channel> = Array(NUM_CHANNELS) { CHANNEL_TABLE[it].copy() }

    /** The channel the radio is on, null before channel evaluation. */
    @Volatile var channel: Mt76Channel? = null

    /*
     * The MCU queues commands without any flow control: the bulk transfer completes as soon as the
     * command is buffered, not once it has been run. Some commands take a while (radio calibration
     * takes about 40 ms), and when too many commands pile up behind them, the MCU stops responding
     * until the adapter is power cycled.
     *
     * While waitResp is set, a command is sent with a sequence number, which makes the MCU send a
     * response once it has run the command, and the next command is only sent after that. The
     * responses arrive on the IN endpoint, so this only works while it is being read. Firmware
     * chunks and client commands (cmd 0) are sent without a sequence number.
     *
     * If a response doesn't come, stop waiting for the rest of the sequence and carry on as before.
     */
    @Volatile private var waitResp = false
    /** Serializes commands that wait for a response. */
    private val cmdLock = ReentrantLock()
    private var lastSeq = 0 // guarded by cmdLock
    private val respLock = ReentrantLock()
    private val respArrived = respLock.newCondition()
    private var respSeq = 0 // guarded by respLock

    // ---- Register access ----

    private fun readRegister(addr: Int): Int {
        var a = addr
        var req = MT_VEND_MULTI_READ
        if ((a and MT_VEND_TYPE_CFG) != 0) {
            req = MT_VEND_READ_CFG
            a = a and MT_VEND_TYPE_CFG.inv()
        }
        val data = usb.controlIn(USB_DIR_IN or USB_TYPE_VENDOR, req, a ushr 16, a and 0xffff, 4, USB_TIMEOUT_MS)
        if (data == null || data.size != 4) {
            Log.e(TAG, "readRegister: control message failed (0x%08x)".format(addr))
            return 0
        }
        return getLe32(data, 0)
    }

    private fun writeRegister(addr: Int, value: Int) {
        var a = addr
        var req = MT_VEND_MULTI_WRITE
        if ((a and MT_VEND_TYPE_CFG) != 0) {
            req = MT_VEND_WRITE_CFG
            a = a and MT_VEND_TYPE_CFG.inv()
        }
        if (!usb.controlOut(USB_DIR_OUT or USB_TYPE_VENDOR, req, a ushr 16, a and 0xffff, le32Bytes(value), USB_TIMEOUT_MS)) {
            Log.e(TAG, "writeRegister: control message failed (0x%08x)".format(addr))
        }
    }

    /** Loads the interrupt vector block, which starts the firmware. */
    private fun loadIvb() {
        if (!usb.controlOut(USB_DIR_OUT or USB_TYPE_VENDOR, MT_VEND_DEV_MODE, FW_LOAD_IVB, 0, null, USB_TIMEOUT_MS)) {
            throw Mt76Exception(EIO, "loading the interrupt vector block failed")
        }
    }

    private fun poll(offset: Int, mask: Int, value: Int): Boolean {
        repeat(POLL_RETRIES) {
            if ((readRegister(offset) and mask) == value) return true
            // usleep_range(10000, 20000)
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private fun readEfuse(addr: Int, len: Int): ByteArray {
        var ctrl = readRegister(MT_EFUSE_CTRL)
        ctrl = ctrl and (MT_EFUSE_CTRL_AIN or MT_EFUSE_CTRL_MODE).inv()
        ctrl = ctrl or MT_EFUSE_CTRL_KICK
        ctrl = ctrl or fieldPrep(MT_EFUSE_CTRL_AIN, addr and 0x0f.inv())
        ctrl = ctrl or fieldPrep(MT_EFUSE_CTRL_MODE, MT_EE_READ)
        writeRegister(MT_EFUSE_CTRL, ctrl)

        if (!poll(MT_EFUSE_CTRL, MT_EFUSE_CTRL_KICK, 0)) throw Mt76Exception(ETIMEDOUT, "EFUSE read at 0x%x timed out".format(addr))

        val data = ByteArray(len)
        for (i in 0 until len step 4) {
            // block data offset (multiple of 32 bits)
            val offset = (addr and 0x0c) + i
            val v = readRegister(MT_EFUSE_DATA_BASE + offset)
            for (b in 0 until minOf(len - i, 4)) data[i + b] = (v ushr (8 * b)).toByte()
        }
        return data
    }

    // ---- MCU messages ----

    /** A message buffer for [len] bytes of payload, with room for the header and trailer. */
    fun allocMessage(len: Int): PacketBuffer =
        // up to 4 bytes of padding
        PacketBuffer.alloc(MT_CMD_HDR_LEN + len + 4 + MT_CMD_HDR_LEN).also { it.reserve(MT_CMD_HDR_LEN) }

    /** Adds the DMA header word ([info] + length) in front and the padding and trailer after. */
    private fun prepMessage(msg: PacketBuffer, info: Int) {
        val len = roundUp4(msg.len)
        val pad = len - msg.len + MT_CMD_HDR_LEN
        setLe32(msg.buf, msg.push(MT_CMD_HDR_LEN), info or fieldPrep(MT_MCU_MSG_LEN, len))
        msg.put(pad)
    }

    private fun prepCommandSeq(msg: PacketBuffer, cmd: Int, seq: Int) {
        prepMessage(
            msg,
            MT_MCU_MSG_TYPE_CMD or fieldPrep(MT_MCU_MSG_PORT, MT_CPU_TX_PORT) or
                fieldPrep(MT_MCU_MSG_CMD_TYPE, cmd) or fieldPrep(MT_MCU_MSG_CMD_SEQ, seq),
        )
    }

    fun prepCommand(msg: PacketBuffer, cmd: Int) = prepCommandSeq(msg, cmd, 0)

    /** Writes a prepared message to the OUT endpoint. */
    fun sendMessage(msg: PacketBuffer): Boolean = usb.bulkOut(EP_OUT, msg.bytes(), msg.len, USB_TIMEOUT_MS)

    /** Called from the IN reader for a response to a command sent with a sequence number. */
    fun handleResponse(seq: Int) {
        respLock.withLock {
            respSeq = seq
            respArrived.signalAll()
        }
    }

    private fun awaitResponse(seq: Int, timeoutMs: Int): Boolean = respLock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        while (respSeq != seq) {
            if (remaining <= 0) return false
            remaining = respArrived.awaitNanos(remaining)
        }
        true
    }

    private fun sendCommand(msg: PacketBuffer, cmd: Int, wait: Boolean = true) {
        var locked = false
        var seq = 0

        if (wait && cmd != 0 && waitResp) {
            cmdLock.lock()
            locked = true
        }
        val ok = try {
            // another command may have stopped the waiting meanwhile
            if (locked && waitResp) {
                // 4-bit sequence number, 0 means no response
                seq = lastSeq % 15 + 1
                lastSeq = seq
                respLock.withLock { respSeq = 0 }
            }

            prepCommandSeq(msg, cmd, seq)
            val sent = sendMessage(msg)

            if (seq != 0 && sent && !awaitResponse(seq, USB_TIMEOUT_MS)) {
                XboxLog.w(TAG, "sendCommand: no response to command $cmd, not waiting")
                waitResp = false
            }
            sent
        } finally {
            if (locked) cmdLock.unlock()
        }
        // PORT: UsbLink.bulkOut can't tell a timeout from other errors (Android's bulkTransfer
        // returns -1 for both), so all bulk failures are EIO; Dongle retries radio init on EIO too.
        if (!ok) throw Mt76Exception(EIO, "bulk transfer of command $cmd failed")
    }

    /** Sends an 802.11 frame (its header + body in [msg]) through the WLAN port. */
    private fun sendWlan(msg: PacketBuffer) {
        val frameLen = msg.len
        // wait for acknowledgment, ignore wireless client identifier (WCID)
        writeTxwi(
            msg.buf, msg.push(MT_TXWI_SIZE),
            flags = fieldPrep(MT_TXWI_FLAGS_MPDU_DENSITY, IEEE80211_HT_MPDU_DENSITY_4),
            rate = fieldPrep(MT_RXWI_RATE_PHY, MT_PHY_TYPE_OFDM),
            ackCtl = MT_TXWI_ACK_CTL_REQ,
            wcid = 0xff,
            lenCtl = frameLen,
        )
        // enhanced distributed channel access (EDCA), wireless information valid (WIV)
        prepMessage(
            msg,
            fieldPrep(MT_TXD_INFO_DPORT, MT_WLAN_PORT) or fieldPrep(MT_TXD_INFO_QSEL, MT_QSEL_EDCA) or
                MT_TXD_INFO_WIV or MT_TXD_INFO_80211,
        )
        if (!sendMessage(msg)) throw Mt76Exception(EIO, "bulk transfer of WLAN frame failed")
    }

    private fun selectFunction(func: Int, value: Int) {
        val msg = allocMessage(8)
        msg.putLe32(func)
        msg.putLe32(value)
        // selects where responses go, so don't wait for one (like mt76)
        sendCommand(msg, MT_CMD_FUN_SET_OP, wait = func != MT_Q_SELECT)
    }

    private fun loadCr(mode: Int) {
        // struct { u8 mode, temperature, channel, padding }
        val msg = allocMessage(4)
        msg.putU8(mode)
        msg.put(3)
        sendCommand(msg, MT_CMD_LOAD_CR)
    }

    /** A command for Microsoft's proprietary firmware. */
    private fun sendMsCommand(cmd: Int, data: ByteArray) {
        val msg = allocMessage(4 + data.size)
        msg.putLe32(cmd)
        msg.putData(data)
        sendCommand(msg, MT_CMD_INIT_GAIN_OP)
    }

    private fun writeBurst(idx: Int, data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        val msg = allocMessage(4 + len)
        // register offset in memory
        msg.putLe32(idx + MT_MCU_MEMMAP_WLAN)
        msg.putData(data, off, len)
        sendCommand(msg, MT_CMD_BURST_WRITE)
    }

    fun setLedMode(mode: Int) {
        val msg = allocMessage(4)
        msg.putLe32(mode)
        sendCommand(msg, MT_CMD_LED_MODE_OP)
    }

    private fun setPowerMode(mode: Int) {
        val msg = allocMessage(4)
        msg.putLe32(mode)
        sendCommand(msg, MT_CMD_POWER_SAVING_OP)
    }

    private fun setWowEnable(enable: Boolean) {
        val msg = allocMessage(4 + 2)
        msg.putLe32(WOW_ENABLE)
        msg.putU8(if (enable) 1 else 0)
        msg.putU8(channel!!.index)
        sendCommand(msg, MT_CMD_WOW_FEATURE)
    }

    /**
     * Turns the radio quiet while RMX isn't using the adapter: MAC TX/RX off, so no beacon and
     * controllers can't reconnect. A later start resets the firmware and initializes everything.
     *
     * Not wake-on-wireless, as the kernel driver does before a USB suspend: the chip keeps WoW's
     * power saving across a firmware reset (only a power cycle clears it), and the radio then
     * switched its WLAN core off and on every second or so (WLAN_FUN_CTRL WLAN_EN clear, WL
     * MTCMOS down), dropping controllers again and again, even though the next start sent the
     * new firmware "WoW off".
     */
    fun suspendRadio() {
        writeRegister(MT_MAC_SYS_CTRL, 0)
        Log.d(TAG, "suspendRadio: radio quiet")
    }

    private fun setWowTraffic(traffic: Int) {
        val msg = allocMessage(4 + 1)
        msg.putLe32(WOW_TRAFFIC)
        msg.putU8(traffic)
        sendCommand(msg, MT_CMD_WOW_FEATURE)
    }

    fun switchChannel(chan: Mt76Channel) {
        // struct { u8 channel, padding1[3]; le16 tx_rx_setting; u8 padding2[10]; u8 bandwidth,
        // tx_power, scan, unknown }: 20 bytes
        val msg = allocMessage(20)
        val o = msg.put(20)
        msg.buf[o] = chan.index.toByte()
        // select TX and RX stream 1
        setLe16(msg.buf, o + 4, 0x0101)
        msg.buf[o + 16] = chan.bandwidth.toByte()
        msg.buf[o + 17] = chan.power.toByte()
        // enable or disable scanning (unknown purpose)
        msg.buf[o + 18] = (if (chan.scan) 1 else 0).toByte()
        sendCommand(msg, MT_CMD_SWITCH_CHANNEL_OP)
    }

    private fun calibrate(calib: Int, value: Int) {
        val msg = allocMessage(8)
        msg.putLe32(calib)
        msg.putLe32(value)
        sendCommand(msg, MT_CMD_CALIBRATION_OP)
    }

    // ---- Firmware ----

    private fun sendFirmwarePart(offset: Int, fw: ByteArray, start: Int, len: Int) {
        var pos = 0
        while (pos < len) {
            var chunkLen = minOf(len - pos, FW_CHUNK_SIZE)
            val msg = allocMessage(chunkLen)
            msg.putData(fw, start + pos, chunkLen)
            chunkLen = roundUp4(chunkLen)

            writeRegister(MT_FCE_DMA_ADDR or MT_VEND_TYPE_CFG, offset + pos)
            writeRegister(MT_FCE_DMA_LEN or MT_VEND_TYPE_CFG, chunkLen shl 16)

            sendCommand(msg, 0)

            val complete = 0xc0000000.toInt() or (chunkLen shl 16)
            if (!poll(MT_FCE_DMA_LEN or MT_VEND_TYPE_CFG, -1, complete)) {
                throw Mt76Exception(ETIMEDOUT, "firmware chunk at 0x%x not taken".format(offset + pos))
            }
            pos += FW_CHUNK_SIZE
        }
    }

    private fun sendFirmware(fw: ByteArray) {
        if (fw.size < MT_FW_HEADER_SIZE) throw Mt76Exception(EINVAL, "firmware too short")
        val ilmLen = getLe32(fw, 0).toLong() and 0xffffffffL
        val dlmLen = getLe32(fw, 4).toLong() and 0xffffffffL
        if (fw.size.toLong() != MT_FW_HEADER_SIZE + ilmLen + dlmLen) {
            throw Mt76Exception(EINVAL, "firmware size ${fw.size} doesn't match its header ($ilmLen + $dlmLen)")
        }
        val buildTime = String(fw, 16, 16, Charsets.US_ASCII).substringBefore('\u0000')
        Log.d(TAG, "sendFirmware: build=$buildTime")

        // configure DMA, enable FCE and packet DMA
        writeRegister(MT_USB_U3DMA_CFG or MT_VEND_TYPE_CFG, MT_USB_DMA_CFG_TX_BULK_EN or MT_USB_DMA_CFG_RX_BULK_EN)
        writeRegister(MT_FCE_PSE_CTRL, 0x01)
        writeRegister(MT_TX_CPU_FROM_FCE_BASE_PTR, 0x00400230)
        writeRegister(MT_TX_CPU_FROM_FCE_MAX_COUNT, 0x01)
        writeRegister(MT_TX_CPU_FROM_FCE_CPU_DESC_IDX, 0x01)
        writeRegister(MT_FCE_PDMA_GLOBAL_CONF, 0x44)
        writeRegister(MT_FCE_SKIP_FS, 0x03)

        // instruction local memory, then data local memory
        sendFirmwarePart(FW_ILM_OFFSET, fw, MT_FW_HEADER_SIZE, ilmLen.toInt())
        sendFirmwarePart(FW_DLM_OFFSET, fw, MT_FW_HEADER_SIZE + ilmLen.toInt(), dlmLen.toInt())
    }

    /** Applies the power-on RF patch. */
    private fun applyRfPatch() {
        val v = readRegister(RF_PATCH or MT_VEND_TYPE_CFG)
        writeRegister(RF_PATCH or MT_VEND_TYPE_CFG, v and (1 shl 19).inv())
    }

    private fun resetFirmware() {
        applyRfPatch()
        loadIvb()
        // wait for reset
        if (!poll(MT_FCE_DMA_ADDR or MT_VEND_TYPE_CFG, 0x80000000.toInt(), 0x80000000.toInt())) {
            throw Mt76Exception(ETIMEDOUT, "firmware reset timed out")
        }
    }

    private fun cfgSet(addr: Int, bits: Int) {
        val a = addr or MT_VEND_TYPE_CFG
        writeRegister(a, readRegister(a) or bits)
    }

    private fun cfgClear(addr: Int, bits: Int) {
        val a = addr or MT_VEND_TYPE_CFG
        writeRegister(a, readRegister(a) and bits.inv())
    }

    /**
     * Resets the WLAN core and powers its domain up, as mainline Linux mt76 does for the MT7612U
     * before loading firmware (mt76x2_reset_wlan + mt76x2u_power_on). The kernel driver this was
     * ported from never does: on Linux the adapter is freshly powered when the driver binds. Here
     * it stays powered between runs, and a firmware restart alone leaves a WLAN core whose power
     * domain dropped out (every MAC register reading 0x00000001) exactly as it was.
     */
    fun powerOnWlan() {
        val fun0 = readRegister(MT_CFG_WLAN_FUN_CTRL or MT_VEND_TYPE_CFG)
        val mtc0 = readRegister(MT_CFG_WLAN_MTC_CTRL or MT_VEND_TYPE_CFG)

        // mt76x2_reset_wlan(dev, true)
        var v = fun0 and MT_WLAN_FUN_CTRL_FRC_WL_ANT_SEL.inv()
        if ((v and MT_WLAN_FUN_CTRL_WLAN_EN) != 0) {
            writeRegister(MT_CFG_WLAN_FUN_CTRL or MT_VEND_TYPE_CFG, v or MT_WLAN_FUN_CTRL_WLAN_RESET_RF)
            Thread.sleep(1)
            v = v and MT_WLAN_FUN_CTRL_WLAN_RESET_RF.inv()
        }
        writeRegister(MT_CFG_WLAN_FUN_CTRL or MT_VEND_TYPE_CFG, v)
        cfgSet(MT_CFG_WLAN_FUN_CTRL, MT_WLAN_FUN_CTRL_WLAN_EN or MT_WLAN_FUN_CTRL_WLAN_CLK_EN)

        // mt76x2u_power_on: WL MTCMOS on, wait for the power acknowledgements
        cfgSet(MT_CFG_WLAN_MTC_CTRL, MT_WLAN_MTC_CTRL_MTCMOS_PWR_UP)
        val up = MT_WLAN_MTC_CTRL_STATE_UP or MT_WLAN_MTC_CTRL_PWR_ACK or MT_WLAN_MTC_CTRL_PWR_ACK_S
        if (!poll(MT_CFG_WLAN_MTC_CTRL or MT_VEND_TYPE_CFG, up, up)) {
            XboxLog.w(TAG, "powerOnWlan: WLAN power domain didn't acknowledge power-up")
        }
        cfgClear(MT_CFG_WLAN_MTC_CTRL, 0x7f shl 16) // memories out of power-down
        Thread.sleep(1)
        cfgClear(MT_CFG_WLAN_MTC_CTRL, 0xf shl 24)
        Thread.sleep(1)
        cfgSet(MT_CFG_WLAN_MTC_CTRL, 0xf shl 24)
        cfgClear(MT_CFG_WLAN_MTC_CTRL, 0xfff)
        cfgClear(0x1204, 1 shl 3) // AD/DA out of power-down
        cfgSet(MT_CFG_WLAN_FUN_CTRL, MT_WLAN_FUN_CTRL_WLAN_EN)
        cfgClear(0x64, 1 shl 18) // release the BBP software reset
        powerOnRf(0)
        powerOnRf(1)

        XboxLog.d(TAG, "powerOnWlan: WLAN_FUN_CTRL 0x%08x -> 0x%08x, WLAN_MTC_CTRL 0x%08x -> 0x%08x, MAC_CSR0=0x%08x".format(
            fun0, readRegister(MT_CFG_WLAN_FUN_CTRL or MT_VEND_TYPE_CFG),
            mtc0, readRegister(MT_CFG_WLAN_MTC_CTRL or MT_VEND_TYPE_CFG), readRegister(MT_MAC_CSR0)))
    }

    /** mt76x2u_power_on_rf: RF bandgap, digital LDO/AFE/ABB/ADDA for one RF unit, then the RF patch. */
    private fun powerOnRf(unit: Int) {
        val shift = if (unit != 0) 8 else 0
        cfgSet(0x130, 1 shl shift)
        Thread.sleep(1)
        cfgSet(0x130, ((1 shl 1) or (1 shl 3) or (1 shl 4) or (1 shl 5)) shl shift)
        Thread.sleep(1)
        cfgClear(0x130, (1 shl 2) shl shift)
        Thread.sleep(1)
        // mt76x2u_power_on_rf_patch
        cfgSet(0x130, (1 shl 0) or (1 shl 16))
        Thread.sleep(1)
        cfgClear(0x1c, 0xff)
        cfgSet(0x1c, 0x30)
        writeRegister(0x14 or MT_VEND_TYPE_CFG, 0x484f)
        Thread.sleep(1)
        cfgSet(0x130, 1 shl 17)
        Thread.sleep(1)
        cfgClear(0x130, 1 shl 16)
        Thread.sleep(1)
        cfgSet(0x14c, (1 shl 19) or (1 shl 20))
        writeRegister(0x530, readRegister(0x530) or 0xf)
    }

    /**
     * Loads [fw] (the adapter firmware: mt76 header + ILM + DLM) and starts it, or, if firmware
     * is already running (the adapter stayed powered), resets the MCU instead.
     */
    fun loadFirmware(fw: ByteArray) {
        if (readRegister(MT_FCE_DMA_ADDR or MT_VEND_TYPE_CFG) != 0) {
            Log.d(TAG, "loadFirmware: resetting firmware...")
            resetFirmware()
            // The MCU needs time to complete its startup sequence after the firmware reset before
            // it can handle the bulk commands sent by initRadio(); without this delay initRadio
            // reliably times out on a warm restart.
            Thread.sleep(500)
            return
        }

        Log.d(TAG, "loadFirmware: loading firmware...")
        sendFirmware(fw)
        writeRegister(MT_FCE_DMA_ADDR or MT_VEND_TYPE_CFG, 0)

        // The warm path (resetFirmware) applies an RF patch before starting the MCU with loadIvb.
        // Without it the RF does not initialise correctly: the chip accepts all commands but never
        // transmits beacons, so controllers can't find the adapter. Apply it here as well.
        applyRfPatch()
        loadIvb()

        // After loadIvb the chip may briefly disconnect from USB as part of its firmware startup.
        // Wait long enough for that so the poll reflects the state of the device after startup.
        // PORT: on Linux the kernel rebinds the re-enumerated device; on Android the UsbLink is
        // then dead, the poll fails and Dongle.start() throws (see its documentation).
        Thread.sleep(500)

        if (!poll(MT_FCE_DMA_ADDR or MT_VEND_TYPE_CFG, 0x01, 0x01)) {
            throw Mt76Exception(ETIMEDOUT, "firmware didn't start")
        }
    }

    // ---- Channels ----

    private fun setChannelCandidates() {
        val best = channel!!.index
        val data = ByteArray(4 * 3 + 4 * (NUM_CHANNELS - 1))
        setLe32(data, 0, 1)
        setLe32(data, 4, best)
        setLe32(data, 8, NUM_CHANNELS - 1)
        var o = 12
        for (chan in channels) {
            if (chan.index != best) {
                setLe32(data, o, chan.index)
                o += 4
            }
        }
        sendMsCommand(MS_SET_CHAN_CANDIDATES, data.copyOf(o))
    }

    private fun readChannelPower(chan: Mt76Channel) {
        val addr: Int
        val idx: Int
        if (chan.bandwidth == MT_PHY_BW_20) {
            addr = MT_EE_TX_POWER_0_START_2G
            idx = 4
        } else {
            // each group has its own power table
            addr = MT_EE_TX_POWER_0_START_5G + chan.group * MT_TX_POWER_GROUP_SIZE_5G
            idx = 5
        }

        val entry = try {
            readEfuse(addr, 8)
        } catch (e: Mt76Exception) {
            Log.e(TAG, "readChannelPower: read EFUSE failed: ${e.message}")
            throw e
        }

        val target = entry[idx].toInt() and 0xff
        val offset = entry[idx + chan.band].toInt() and 0xff

        // increase or decrease power by offset (in 0.5 dB steps)
        chan.power = if ((offset and 0x80) != 0) {
            (if ((offset and 0x40) != 0) target + (offset and 0x3f) else target - (offset and 0x3f)) and 0xff
        } else {
            target
        }
    }

    private fun evaluateChannels() {
        channel = null
        for (i in 0 until NUM_CHANNELS) channels[i] = CHANNEL_TABLE[i].copy()

        var pow = 0
        for (chan in channels) {
            readChannelPower(chan)
            switchChannel(chan)
            // pick the highest power channel seen first (the last channel might not be the best)
            if (chan.power > pow) {
                channel = chan
                pow = chan.power
            }
            XboxLog.d(TAG, "evaluateChannels: channel=${chan.index}, power=${chan.power}")
        }
        if (channel == null) channel = channels.last()
    }

    /**
     * A channel number to use instead of the evaluated one (0 = automatic). The evaluation picks
     * the first channel with the highest allowed transmit power, which is every 5 GHz channel
     * alike, so it always lands on 36 whatever else uses it; a fixed channel can avoid busy ones.
     */
    @Volatile var preferredChannel = 0

    private fun initChannels() {
        // enable promiscuous mode
        writeRegister(MT_RX_FILTR_CFG, 0x014f13)
        evaluateChannels()
        // disable promiscuous mode
        writeRegister(MT_RX_FILTR_CFG, 0x017f17)

        if (preferredChannel != 0) {
            val preferred = channels.firstOrNull { it.index == preferredChannel }
            if (preferred != null) channel = preferred
            else XboxLog.w(TAG, "initChannels: channel $preferredChannel isn't available, using ${channel?.index}")
        }

        val chan = channel!!
        XboxLog.d(TAG, "initChannels: channel=${chan.index}")

        chan.scan = true
        switchChannel(chan)
        setPowerMode(MT_RADIO_OFF)
        Thread.sleep(50)
        setPowerMode(MT_RADIO_ON)
        chan.scan = false
        switchChannel(chan)

        setChannelCandidates()
    }

    // ---- Radio init ----

    private fun setIdleTime() {
        // prevent wireless clients from disconnecting when idle
        sendMsCommand(MS_SET_IDLE_TIME, le32Bytes(64))
    }

    private fun initAddress() {
        readEfuse(MT_EE_MAC_ADDR, ETH_ALEN).copyInto(address)
        Log.d(TAG, "initAddress: fuse_address=${macToString(address)}")

        // some addresses start with 6c:5d:3a, but clients only connect to 62:45:bx:xx:xx:xx
        if (address[0] != 0x62.toByte()) {
            address[0] = 0x62
            address[1] = 0x45
            address[2] = 0xbd.toByte()
            Log.d(TAG, "initAddress: address=${macToString(address)}")
        }

        writeBurst(MT_MAC_ADDR_DW0, address)
        writeBurst(MT_MAC_BSSID_DW0, address)
        sendMsCommand(MS_SET_MAC_ADDRESS, address)
    }

    private fun calibrateCrystal() {
        var trim = readEfuse(MT_EE_XTAL_TRIM_2, 4)
        // u16 val, s8 offset, as in mt76
        var v = ((trim[3].toInt() and 0xff) shl 8) or (trim[2].toInt() and 0xff)
        var offset = v and 0x7f
        if ((v and 0xff) == 0xff) offset = 0 else if ((v and 0x80) != 0) offset = -offset

        v = v ushr 8
        if (v == 0 || v == 0xff) {
            trim = readEfuse(MT_EE_XTAL_TRIM_1, 4)
            v = ((trim[3].toInt() and 0xff) shl 8) or (trim[2].toInt() and 0xff)
            v = v and 0xff
            if (v == 0 || v == 0xff) v = 0x14
        }

        v = ((v and 0x7f) + offset) and 0xffff
        val ctrl = readRegister(MT_XO_CTRL5 or MT_VEND_TYPE_CFG)
        writeRegister(MT_XO_CTRL5 or MT_VEND_TYPE_CFG, (ctrl and MT_XO_CTRL5_C2_VAL.inv()) or (v shl 8))
        writeRegister(MT_XO_CTRL6 or MT_VEND_TYPE_CFG, MT_XO_CTRL6_C2_CTRL)
        writeRegister(MT_CMB_CTRL, 0x0091a7ff)
    }

    private fun calibrateRadio() {
        // configure automatic gain control (AGC)
        writeRegister(mtBbpAgc(8), 0x18365efa)
        writeRegister(mtBbpAgc(9), 0x18365efa)

        // reset required for reliable WLAN associations
        writeRegister(MT_MAC_SYS_CTRL, 0)
        writeRegister(MT_RF_BYPASS_0, 0)
        writeRegister(MT_RF_SETTING_0, 0)

        calibrate(MT_MCU_CAL_TEMP_SENSOR, 0)
        calibrate(MT_MCU_CAL_RXDCOC, 1)
        calibrate(MT_MCU_CAL_RC, 0)

        writeRegister(MT_MAC_SYS_CTRL, MT_MAC_SYS_CTRL_ENABLE_RX or MT_MAC_SYS_CTRL_ENABLE_TX)
    }

    private fun initRegisters() {
        writeRegister(MT_MAC_SYS_CTRL, MT_MAC_SYS_CTRL_RESET_BBP or MT_MAC_SYS_CTRL_RESET_CSR)
        writeRegister(MT_USB_DMA_CFG, 0)
        writeRegister(MT_MAC_SYS_CTRL, 0)
        writeRegister(MT_PWR_PIN_CFG, 0)
        writeRegister(MT_LDO_CTRL_1, 0x6b006464)
        writeRegister(MT_WPDMA_GLO_CFG, 0x70)
        writeRegister(MT_WMM_AIFSN, 0x2273)
        writeRegister(MT_WMM_CWMIN, 0x2344)
        writeRegister(MT_WMM_CWMAX, 0x34aa)
        writeRegister(MT_FCE_DMA_ADDR, 0x041200)
        writeRegister(MT_TSO_CTRL, 0)
        writeRegister(MT_PBF_SYS_CTRL, 0x080c00)
        writeRegister(MT_PBF_TX_MAX_PCNT, 0x1fbf1f1f)
        writeRegister(MT_FCE_PSE_CTRL, 0x01)
        writeRegister(MT_MAC_SYS_CTRL, MT_MAC_SYS_CTRL_ENABLE_RX or MT_MAC_SYS_CTRL_ENABLE_TX)
        writeRegister(MT_AUTO_RSP_CFG, 0x13)
        writeRegister(MT_MAX_LEN_CFG, 0x3e3fff)
        writeRegister(MT_AMPDU_MAX_LEN_20M1S, 0xfffc9855.toInt())
        writeRegister(MT_AMPDU_MAX_LEN_20M2S, 0xff)
        writeRegister(MT_BKOFF_SLOT_CFG, 0x0109)
        writeRegister(MT_PWR_PIN_CFG, 0)
        writeRegister(mtEdcaCfgAc(0), 0x064320)
        writeRegister(mtEdcaCfgAc(1), 0x0a4700)
        writeRegister(mtEdcaCfgAc(2), 0x043238)
        writeRegister(mtEdcaCfgAc(3), 0x03212f)
        writeRegister(MT_TX_PIN_CFG, 0x150f0f)
        writeRegister(MT_TX_SW_CFG0, 0x101001)
        writeRegister(MT_TX_SW_CFG1, 0x010000)
        writeRegister(MT_TXOP_CTRL_CFG, 0x10583f)
        writeRegister(MT_TX_TIMEOUT_CFG, 0x0a0f90)
        writeRegister(MT_TX_RETRY_CFG, 0x47d01f0f)
        writeRegister(MT_CCK_PROT_CFG, 0x03f40003)
        writeRegister(MT_OFDM_PROT_CFG, 0x03f40003)
        writeRegister(MT_MM20_PROT_CFG, 0x01742004)
        writeRegister(MT_GF20_PROT_CFG, 0x01742004)
        writeRegister(MT_GF40_PROT_CFG, 0x03f42084)
        writeRegister(MT_EXP_ACK_TIME, 0x2c00dc)
        writeRegister(MT_TX_ALC_CFG_2, 0x22160a00)
        writeRegister(MT_TX_ALC_CFG_3, 0x22160a76)
        writeRegister(MT_TX_ALC_CFG_0, 0x3f3f1818)
        writeRegister(MT_TX_ALC_CFG_4, 0x0606)
        writeRegister(MT_PIFS_TX_CFG, 0x060fff)
        writeRegister(MT_RX_FILTR_CFG, 0x017f17)
        writeRegister(MT_LEGACY_BASIC_RATE, 0x017f)
        writeRegister(MT_HT_BASIC_RATE, 0x8003)
        writeRegister(MT_PN_PAD_MODE, 0x02)
        writeRegister(MT_TXOP_HLDR_ET, 0x02)
        writeRegister(MT_TX_PROT_CFG6, 0xe3f42004.toInt())
        writeRegister(MT_TX_PROT_CFG7, 0xe3f42084.toInt())
        writeRegister(MT_TX_PROT_CFG8, 0xe3f42104.toInt())
        writeRegister(MT_DACCLK_EN_DLY_CFG, 0)
        writeRegister(MT_RF_PA_MODE_ADJ0, 0xee000000.toInt())
        writeRegister(MT_RF_PA_MODE_ADJ1, 0xee000000.toInt())
        writeRegister(MT_TX0_RF_GAIN_CORR, 0x0f3c3c3c)
        writeRegister(MT_TX1_RF_GAIN_CORR, 0x0f3c3c3c)
        writeRegister(MT_PBF_CFG, 0x1efebcf5)
        writeRegister(MT_PAUSE_ENABLE_CONTROL1, 0x0a)
        writeRegister(MT_RF_BYPASS_0, 0x7f000000)
        writeRegister(MT_RF_SETTING_0, 0x1a800000)
        writeRegister(MT_XIFS_TIME_CFG, 0x33a40e0a)
        writeRegister(MT_FCE_L2_STUFF, 0x03ff0223)
        writeRegister(MT_TX_RTS_CFG, 0)
        writeRegister(MT_BEACON_TIME_CFG, 0x0640)
        writeRegister(MT_EXT_CCA_CFG, 0xf0e4)
        writeRegister(MT_CH_TIME_CFG, 0x015f)
    }

    /*
     * The WCID attribute/IV/key tables and the shared key tables live in chip SRAM that the
     * firmware never clears. After a power cycle they hold random data, so a WCID handed to a new
     * client can already have a pairwise cipher configured. The hardware then tries to decrypt the
     * controller's plaintext GIP announce with a garbage key and drops it: the controller
     * associates, its light goes solid, and nothing else happens. Mainline mt76x2u clears these
     * tables in mt76x2u_init_hardware(); do the same.
     */
    private fun clearRange(start: Int, len: Int) {
        val zero = ByteArray(32)
        var s = start
        var remaining = len
        while (remaining > 0) {
            val n = minOf(remaining, zero.size)
            writeBurst(s, zero, 0, n)
            s += n
            remaining -= n
        }
    }

    private fun clearKeys() {
        for (i in 0 until NUM_WCID) {
            // Client address entries too: the adapter stays powered between runs, and a stale
            // entry holding a controller's address next to its new one confuses the chip's
            // matching of received frames to clients. Entry 0 isn't a client's.
            if (i != 0) clearRange(mtWcidAddr(i), 8)
            clearRange(mtWcidAttr(i), 4)
            clearRange(mtWcidIv(i), 8)
            clearRange(mtWcidKey(i), 32)
        }
        // shared keys: 8 BSS x 4 key indices x 32 bytes per bank
        clearRange(MT_SKEY_BASE_0, 8 * 4 * 32)
        clearRange(MT_SKEY_BASE_1, 8 * 4 * 32)
        // shared key modes: 2 BSS per register, 8 BSS per bank
        clearRange(MT_SKEY_MODE_BASE_0, 4 * 4)
        clearRange(MT_SKEY_MODE_BASE_1, 4 * 4)
    }

    private fun initRadioSteps() {
        selectFunction(MT_Q_SELECT, 1)
        setPowerMode(MT_RADIO_ON)
        loadCr(MT_RF_BBP_CR)
        initRegisters()
        clearKeys()
        calibrateCrystal()
        initAddress()
        setIdleTime()
        calibrateRadio()
        initChannels()

        // mandatory delay after channel change
        Thread.sleep(1000)

        // A warm firmware reset (the adapter stayed powered, e.g. RMX restarted) doesn't reset
        // the chip's DMA routing, so a wake-on-wireless setup from before could still forward
        // received frames to the host's wake path, dropping the controllers' GIP announce.
        // Restore normal routing before setting up the beacon; harmless after a cold start.
        setWowTraffic(WOW_TO_FIRMWARE)
        setWowEnable(false)

        setPairing(false)

        // The adapter is the access point and has to stay awake: make sure the MAC's own
        // sleep-between-beacons timer is off (neither xone nor the reset default sets it, but
        // nothing cleared it either, and a warm-reset chip keeps whatever was there).
        val wake = readRegister(MT_AUTO_WAKEUP_CFG)
        if ((wake and MT_AUTO_WAKEUP_EN) != 0) {
            XboxLog.w(TAG, "initRadio: MAC auto-sleep was on (AUTO_WAKEUP_CFG=0x%08x), turning it off".format(wake))
            writeRegister(MT_AUTO_WAKEUP_CFG, wake and MT_AUTO_WAKEUP_EN.inv())
        }
        XboxLog.d(TAG, "initRadio: ${powerState()}")
    }

    /** Tells the firmware to put the radio in its on (full power) state, confirmed. */
    fun wakeRadio() = withConfirmation { setPowerMode(MT_RADIO_ON) }

    /**
     * Whether the chip answers register reads. While the radio runs, MAC_SYS_CTRL has TX and RX
     * enabled (0x0c); a wedged adapter answers every read with the same placeholder (0x00000001)
     * and stops passing controller traffic.
     */
    fun registersAnswer(): Boolean {
        val v = readRegister(MT_MAC_SYS_CTRL)
        val txRx = MT_MAC_SYS_CTRL_ENABLE_TX or MT_MAC_SYS_CTRL_ENABLE_RX
        return (v and txRx) == txRx && (v and MT_MAC_SYS_CTRL_RESET_CSR) == 0
    }

    /**
     * Diagnostics: the MAC's power and client-drop state, read over USB. Register reads that
     * return the same odd value everywhere point at a chip whose MAC isn't accessible (asleep).
     */
    fun powerState(): String {
        fun r(a: Int) = "%08x".format(readRegister(a))
        return "WLAN_FUN_CTRL=${r(MT_CFG_WLAN_FUN_CTRL or MT_VEND_TYPE_CFG)} " +
            "WLAN_MTC_CTRL=${r(MT_CFG_WLAN_MTC_CTRL or MT_VEND_TYPE_CFG)} MAC_CSR0=${r(MT_MAC_CSR0)} " +
            "MAC_SYS_CTRL=${r(MT_MAC_SYS_CTRL)} MAC_STATUS=${r(MT_MAC_STATUS)} " +
            "PWR_PIN=${r(MT_PWR_PIN_CFG)} AUTO_WAKEUP=${r(MT_AUTO_WAKEUP_CFG)} " +
            "AUX_CLK=${r(MT_AUX_CLK_CFG)} WCID_DROP=${r(MT_WCID_DROP_BASE)} " +
            "BEACON_TIME=${r(MT_BEACON_TIME_CFG)} RX_FILTR=${r(MT_RX_FILTR_CFG)}"
    }

    /**
     * Initializes the radio after [loadFirmware]. Needs [EP_IN_CMD] to be read already (command
     * responses arrive there).
     */
    fun initRadio() {
        // Initialization sends over a hundred commands in a row, including the calibrations, so
        // wait for each one to be run (see sendCommand()).
        waitResp = true
        try {
            initRadioSteps()
        } finally {
            waitResp = false
        }
    }

    // ---- Beacon, pairing, clients ----

    private fun writeBeacon(pair: Boolean) {
        // information element with Microsoft's OUI (00:50:f2), probably includes the channel pair
        val ie = bytesOf(
            0x00, 0x00, 0xdd, 0x10, 0x00, 0x50, 0xf2, 0x11,
            0x01, 0x10, if (pair) 1 else 0, 0xa5, 0x30, 0x99, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        ie[14] = (channel?.index ?: 1).toByte()

        val mgmtLen = IEEE80211_HDR_3ADDR_LEN + IEEE80211_BEACON_BODY_LEN
        val b = ByteArray(MT_TXWI_SIZE + mgmtLen + ie.size)

        // generate beacon timestamp, use hardware sequence control
        writeTxwi(
            b, 0,
            flags = MT_TXWI_FLAGS_TS,
            rate = fieldPrep(MT_RXWI_RATE_PHY, MT_PHY_TYPE_OFDM),
            ackCtl = MT_TXWI_ACK_CTL_NSEQ,
            wcid = 0,
            lenCtl = mgmtLen + ie.size,
        )
        writeHdr3Addr(
            b, MT_TXWI_SIZE, IEEE80211_FTYPE_MGMT or IEEE80211_STYPE_BEACON, 0,
            BROADCAST_ADDR, address, address,
        )
        // timestamp (8 bytes) stays 0; default beacon interval (100 ms), original capability info
        val body = MT_TXWI_SIZE + IEEE80211_HDR_3ADDR_LEN
        setLe16(b, body + 8, 100)
        setLe16(b, body + 10, 0xc631)
        ie.copyInto(b, MT_TXWI_SIZE + mgmtLen)

        writeBurst(MT_BEACON_BASE, b)
    }

    /** Switches the beacon (and RX filter) between pairing and normal mode. */
    fun setPairing(enable: Boolean) {
        writeRegister(MT_RX_FILTR_CFG, if (enable) 0x014f13 else 0x017f17)
        writeBeacon(enable)

        // enable the TSF timer and TBTT timer, TSF timer in AP mode, activate beacon transmission
        writeRegister(
            MT_BEACON_TIME_CFG,
            MT_BEACON_TIME_CFG_BEACON_TX or MT_BEACON_TIME_CFG_TBTT_EN or MT_BEACON_TIME_CFG_SYNC_MODE or
                MT_BEACON_TIME_CFG_TIMER_EN or fieldPrep(MT_BEACON_TIME_CFG_INTVAL, 0x0640),
        )
    }

    /** Answers a controller's pairing request. */
    fun pairClient(addr: ByteArray) {
        val data = bytesOf(0x00, 0x45, 0x55, 0x01, 0x0f, 0x8f, 0xff, 0x87, 0x1f)
        val msg = allocMessage(MT_TXWI_SIZE + IEEE80211_HDR_3ADDR_LEN + 2 + data.size)
        msg.reserve(MT_TXWI_SIZE)
        writeHdr3Addr(
            msg.buf, msg.put(IEEE80211_HDR_3ADDR_LEN), IEEE80211_FTYPE_MGMT or WLAN_RESERVED, 0,
            addr, address, address,
        )
        msg.putU8(WLAN_RESERVED)
        msg.putU8(CLIENT_PAIR_RESP)
        msg.putData(data)
        sendWlan(msg)
    }

    /** Gives the controller [addr] the hardware slot [wcid] (1..16) and answers its association. */
    fun associateClient(wcid: Int, addr: ByteArray) {
        val data = bytesOf(wcid - 1, 0x00, 0x00, 0x00, 0x40, 0x1f, 0x00, 0x00)
        val mgmtLen = IEEE80211_HDR_3ADDR_LEN + IEEE80211_ASSOC_RESP_BODY_LEN

        val msg = allocMessage(MT_TXWI_SIZE + mgmtLen + 8)
        msg.reserve(MT_TXWI_SIZE)
        val o = msg.put(mgmtLen)
        writeHdr3Addr(msg.buf, o, IEEE80211_FTYPE_MGMT or IEEE80211_STYPE_ASSOC_RESP, 0, addr, address, address)
        // capab_info 0; original status code and association ID
        setLe16(msg.buf, o + IEEE80211_HDR_3ADDR_LEN + 2, 0x0110)
        setLe16(msg.buf, o + IEEE80211_HDR_3ADDR_LEN + 4, 0x0f00)
        msg.put(8)

        // The chip buffers commands and runs them later, while a WLAN frame goes out at once: the
        // association reply could reach the controller before the chip knows its address, and the
        // controller's first frames would be untagged (seen on hardware). Have the chip confirm
        // both commands first.
        // Diagnostics: the chip has been switching its WLAN core off at this point; find the step.
        val before = wlanCoreOn()
        withConfirmation { writeBurst(mtWcidAddr(wcid), addr, 0, ETH_ALEN) }
        val afterAddr = wlanCoreOn()
        withConfirmation { sendMsCommand(MS_ADD_CLIENT, data) }
        val afterAdd = wlanCoreOn()
        sendWlan(msg)
        val afterReply = wlanCoreOn()
        Thread.sleep(5)
        val later = wlanCoreOn()
        XboxLog.d(TAG, "associateClient: WLAN core on: before=$before, after address=$afterAddr, " +
            "after ADD_CLIENT=$afterAdd, after reply sent=$afterReply, 5 ms later=$later")
    }

    /** Whether the WLAN core is enabled (always-on CFG register, readable even when it's off). */
    fun wlanCoreOn(): Boolean =
        (readRegister(MT_CFG_WLAN_FUN_CTRL or MT_VEND_TYPE_CFG) and MT_WLAN_FUN_CTRL_WLAN_EN) != 0

    /** The chip's address-table entry for [wcid] (MAC + block-ack mask, 8 bytes), read back over USB. */
    fun readWcidAddr(wcid: Int): ByteArray {
        val a = mtWcidAddr(wcid)
        return le32Bytes(readRegister(a)) + le32Bytes(readRegister(a + 4))
    }

    /** Writes [addr] into [wcid]'s address-table entry again, confirmed. */
    fun rewriteWcidAddr(wcid: Int, addr: ByteArray) = withConfirmation {
        writeBurst(mtWcidAddr(wcid), addr, 0, ETH_ALEN)
    }

    /**
     * Runs [block] with every command waiting until the chip has run it (as during [initRadio]).
     * If a confirmation doesn't come, sendCommand() logs it and stops waiting.
     */
    private fun withConfirmation(block: () -> Unit) {
        val was = waitResp
        waitResp = true
        try {
            block()
        } finally {
            waitResp = was
        }
    }

    /** Sends one of the adapter's client commands (e.g. [CLIENT_ENABLE_ENCRYPTION]) to a client. */
    fun sendClientCommand(wcid: Int, addr: ByteArray, cmd: Int, data: ByteArray?) {
        val len = data?.size ?: 0
        val info = bytesOf(0x00, 0x00, 0x00, wcid - 1, 0x00, 0x00, 0x00, 0x00)
        val msg = allocMessage(info.size + MT_TXWI_SIZE + IEEE80211_HDR_3ADDR_LEN + 2 + len)

        msg.putData(info)
        // wait for acknowledgment
        writeTxwi(
            msg.buf, msg.put(MT_TXWI_SIZE),
            flags = fieldPrep(MT_TXWI_FLAGS_MPDU_DENSITY, IEEE80211_HT_MPDU_DENSITY_4),
            rate = fieldPrep(MT_RXWI_RATE_PHY, MT_PHY_TYPE_OFDM),
            ackCtl = MT_TXWI_ACK_CTL_REQ,
            wcid = wcid - 1,
            lenCtl = IEEE80211_HDR_3ADDR_LEN + 2 + len,
        )
        writeHdr3Addr(
            msg.buf, msg.put(IEEE80211_HDR_3ADDR_LEN), IEEE80211_FTYPE_MGMT or WLAN_RESERVED, 0,
            addr, address, address,
        )
        msg.putU8(WLAN_RESERVED)
        msg.putU8(cmd)
        if (data != null) msg.putData(data)

        sendCommand(msg, 0)
    }

    /** Installs a client's AES-CCMP pairwise key (16 bytes) in slot [wcid]. */
    fun setClientKey(wcid: Int, key: ByteArray) {
        if (key.size != WCID_KEY_LEN) throw Mt76Exception(EINVAL, "key must be $WCID_KEY_LEN bytes, not ${key.size}")
        val iv = bytesOf(0x01, 0x00, 0x00, 0x20, 0x00, 0x00, 0x00, 0x00)
        val attr = fieldPrep(MT_WCID_ATTR_PKEY_MODE, MT_CIPHER_AES_CCMP) or MT_WCID_ATTR_PAIRWISE

        writeBurst(mtWcidKey(wcid), key)
        writeBurst(mtWcidIv(wcid), iv)
        writeBurst(mtWcidAttr(wcid), le32Bytes(attr))
    }

    /** Frees slot [wcid] in the firmware and clears its address, IV, attributes and key. */
    fun removeClient(wcid: Int) = withConfirmation {
        // confirmed, so these can't pile up ahead of the next association's commands
        sendMsCommand(MS_REMOVE_CLIENT, bytesOf(wcid - 1, 0x00, 0x00, 0x00))
        writeBurst(mtWcidAddr(wcid), ByteArray(ETH_ALEN))
        writeBurst(mtWcidIv(wcid), ByteArray(8))
        writeBurst(mtWcidAttr(wcid), ByteArray(4))
        writeBurst(mtWcidKey(wcid), ByteArray(WCID_KEY_LEN))
    }

    companion object {
        private const val TAG = "RmxXboxMt76"

        private const val POLL_RETRIES = 50
        // PORT: usleep_range(10000, 20000); the upper bound, so a poll gets its full ~1 s.
        private const val POLL_INTERVAL_MS = 20L

        private const val RF_PATCH = 0x0130
        private const val FW_LOAD_IVB = 0x12
        private const val FW_ILM_OFFSET = 0x080000
        private const val FW_DLM_OFFSET = 0x110800
        private const val FW_CHUNK_SIZE = 0x3800

        /* wireless channel bands */
        private const val CH_2G_LOW = 0x01
        private const val CH_2G_MID = 0x02
        private const val CH_2G_HIGH = 0x03
        private const val CH_5G_LOW = 0x01
        private const val CH_5G_HIGH = 0x02

        private const val WCID_KEY_LEN = 16
        /** WCID 0 is unused, clients use 1..16. */
        private const val NUM_WCID = 17

        /* commands for Microsoft's firmware (sendMsCommand) */
        private const val MS_SET_MAC_ADDRESS = 0x00
        private const val MS_ADD_CLIENT = 0x01
        private const val MS_REMOVE_CLIENT = 0x02
        private const val MS_SET_IDLE_TIME = 0x05
        private const val MS_SET_CHAN_CANDIDATES = 0x07

        /* wake-on-wireless features and traffic routing */
        private const val WOW_ENABLE = 0x01
        private const val WOW_TRAFFIC = 0x03
        private const val WOW_TO_FIRMWARE = 0x00
        private const val WOW_TO_HOST = 0x01

        private val BROADCAST_ADDR = bytesOf(0xff, 0xff, 0xff, 0xff, 0xff, 0xff)

        private val CHANNEL_TABLE = arrayOf(
            Mt76Channel(0x01, CH_2G_LOW, MT_PHY_BW_20, 0, true, 0),
            Mt76Channel(0x06, CH_2G_MID, MT_PHY_BW_20, 0, true, 0),
            Mt76Channel(0x0b, CH_2G_HIGH, MT_PHY_BW_20, 0, true, 0),
            Mt76Channel(0x24, CH_5G_LOW, MT_PHY_BW_40, MT_CH_5G_UNII_1, true, 0),
            Mt76Channel(0x28, CH_5G_LOW, MT_PHY_BW_40, MT_CH_5G_UNII_1, false, 0),
            Mt76Channel(0x2c, CH_5G_HIGH, MT_PHY_BW_40, MT_CH_5G_UNII_1, true, 0),
            Mt76Channel(0x30, CH_5G_HIGH, MT_PHY_BW_40, MT_CH_5G_UNII_1, false, 0),
            Mt76Channel(0x95, CH_5G_LOW, MT_PHY_BW_80, MT_CH_5G_UNII_3, true, 0),
            Mt76Channel(0x99, CH_5G_LOW, MT_PHY_BW_80, MT_CH_5G_UNII_3, false, 0),
            Mt76Channel(0x9d, CH_5G_HIGH, MT_PHY_BW_80, MT_CH_5G_UNII_3, true, 0),
            Mt76Channel(0xa1, CH_5G_HIGH, MT_PHY_BW_80, MT_CH_5G_UNII_3, false, 0),
            Mt76Channel(0xa5, CH_5G_HIGH, MT_PHY_BW_80, MT_CH_5G_UNII_3, false, 0),
        )
    }
}
