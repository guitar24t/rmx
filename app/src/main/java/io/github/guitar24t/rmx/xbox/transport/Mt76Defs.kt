// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Registers, message layouts and helpers for the MT76 chip in the Xbox Wireless Adapter.
 *
 * Based on xone's transport/mt76_defs.h and transport/mt76.h (https://github.com/dlundqvist/xone),
 * GPL-2.0-or-later:
 *   Copyright (C) 2021-2024 Severin von Wnuck-Lipinski <severinvonw@outlook.de> and contributors
 * which is based on code from the open source mt76 driver:
 *   Copyright (C) Felix Fietkau <nbd@nbd.name>
 *   Copyright (C) Lorenzo Bianconi <lorenzo.bianconi83@gmail.com>
 *   Copyright (C) Stanislaw Gruszka <stf_xl@wp.pl>
 *
 * Only the definitions RMX uses are here. Masks are written out as hex (the C GENMASK/BIT form is
 * in the comment next to each one).
 */
package io.github.guitar24t.rmx.xbox.transport

import java.io.IOException

// ---- Endpoints, buffer sizes (USB) ----

/** Bulk IN endpoint for MCU responses and events (endpoint 5). */
internal const val EP_IN_CMD = 0x85
/** Bulk IN endpoint for received 802.11 frames (endpoint 4). */
internal const val EP_IN_WLAN = 0x84
/** Bulk OUT endpoint for MCU commands and 802.11 frames (endpoint 4). */
internal const val EP_OUT = 0x04

internal const val USB_DIR_OUT = 0x00
internal const val USB_DIR_IN = 0x80
internal const val USB_TYPE_VENDOR = 0x40

/** Timeout of control and bulk transfers and of command responses, in ms. */
internal const val USB_TIMEOUT_MS = 1000

// ---- Vendor requests ----

internal const val MT_VEND_DEV_MODE = 0x01
internal const val MT_VEND_MULTI_WRITE = 0x06
internal const val MT_VEND_MULTI_READ = 0x07
internal const val MT_VEND_WRITE_CFG = 0x46
internal const val MT_VEND_READ_CFG = 0x47

/** Marks a register address that is accessed with the *_CFG vendor requests. BIT(30) */
internal const val MT_VEND_TYPE_CFG = 0x40000000

// ---- Registers ----

internal const val MT_CMB_CTRL = 0x0020

internal const val MT_EFUSE_CTRL = 0x0024
internal const val MT_EFUSE_CTRL_MODE = 0x000000c0 // GENMASK(7, 6)
internal const val MT_EFUSE_CTRL_AIN = 0x03ff0000 // GENMASK(25, 16)
internal const val MT_EFUSE_CTRL_KICK = 0x40000000 // BIT(30)
internal const val MT_EFUSE_DATA_BASE = 0x0028

internal const val MT_LDO_CTRL_1 = 0x0070

internal const val MT_XO_CTRL5 = 0x0114
internal const val MT_XO_CTRL5_C2_VAL = 0x00007f00 // GENMASK(14, 8)
internal const val MT_XO_CTRL6 = 0x0118
internal const val MT_XO_CTRL6_C2_CTRL = 0x00007f00 // GENMASK(14, 8)

internal const val MT_USB_U3DMA_CFG = 0x9018
internal const val MT_USB_DMA_CFG_RX_BULK_EN = 0x00400000 // BIT(22)
internal const val MT_USB_DMA_CFG_TX_BULK_EN = 0x00800000 // BIT(23)

internal const val MT_WPDMA_GLO_CFG = 0x0208
internal const val MT_WMM_AIFSN = 0x0214
internal const val MT_WMM_CWMIN = 0x0218
internal const val MT_WMM_CWMAX = 0x021c
internal const val MT_FCE_DMA_ADDR = 0x0230
internal const val MT_FCE_DMA_LEN = 0x0234
internal const val MT_USB_DMA_CFG = 0x0238
internal const val MT_TSO_CTRL = 0x0250

internal const val MT_PBF_SYS_CTRL = 0x0400
internal const val MT_PBF_CFG = 0x0404
internal const val MT_PBF_TX_MAX_PCNT = 0x0408

internal const val MT_RF_BYPASS_0 = 0x0504
internal const val MT_RF_SETTING_0 = 0x050c

internal const val MT_FCE_PSE_CTRL = 0x0800
internal const val MT_FCE_L2_STUFF = 0x080c

internal const val MT_TX_CPU_FROM_FCE_BASE_PTR = 0x09a0
internal const val MT_TX_CPU_FROM_FCE_MAX_COUNT = 0x09a4
internal const val MT_TX_CPU_FROM_FCE_CPU_DESC_IDX = 0x09a8
internal const val MT_FCE_PDMA_GLOBAL_CONF = 0x09c4
internal const val MT_FCE_SKIP_FS = 0x0a6c
internal const val MT_PAUSE_ENABLE_CONTROL1 = 0x0a38

internal const val MT_MAC_SYS_CTRL = 0x1004
internal const val MT_MAC_SYS_CTRL_RESET_CSR = 0x01 // BIT(0)
internal const val MT_MAC_SYS_CTRL_RESET_BBP = 0x02 // BIT(1)
internal const val MT_MAC_SYS_CTRL_ENABLE_TX = 0x04 // BIT(2)
internal const val MT_MAC_SYS_CTRL_ENABLE_RX = 0x08 // BIT(3)

internal const val MT_MAC_ADDR_DW0 = 0x1008
internal const val MT_MAC_BSSID_DW0 = 0x1010
internal const val MT_MAX_LEN_CFG = 0x1018
internal const val MT_AMPDU_MAX_LEN_20M1S = 0x1030
internal const val MT_AMPDU_MAX_LEN_20M2S = 0x1034

internal const val MT_XIFS_TIME_CFG = 0x1100
internal const val MT_BKOFF_SLOT_CFG = 0x1104
internal const val MT_CH_TIME_CFG = 0x110c

internal const val MT_BEACON_TIME_CFG = 0x1114
internal const val MT_BEACON_TIME_CFG_INTVAL = 0x0000ffff // GENMASK(15, 0)
internal const val MT_BEACON_TIME_CFG_TIMER_EN = 0x00010000 // BIT(16)
internal const val MT_BEACON_TIME_CFG_SYNC_MODE = 0x00060000 // GENMASK(18, 17)
internal const val MT_BEACON_TIME_CFG_TBTT_EN = 0x00080000 // BIT(19)
internal const val MT_BEACON_TIME_CFG_BEACON_TX = 0x00100000 // BIT(20)

internal const val MT_PWR_PIN_CFG = 0x1204

// MAC power-save block (same layout across the RT2860/MT76x0/MT76x2 MAC family)
internal const val MT_MAC_STATUS = 0x1200
internal const val MT_AUTO_WAKEUP_CFG = 0x1208
internal const val MT_AUTO_WAKEUP_EN = 0x00008000 // BIT(15): sleep between beacons, wake on a timer
internal const val MT_AUX_CLK_CFG = 0x120c
internal const val MT_WCID_DROP_BASE = 0x106c // one bit per client: drop frames sent to it
internal const val MT_MAC_CSR0 = 0x1000 // chip ID and revision; reads garbage while the MAC is unpowered

// Always-on (CFG space) power control, from mainline mt76 (mt76x02_regs.h, mt76x2/usb_init.c)
internal const val MT_CFG_WLAN_FUN_CTRL = 0x0080
internal const val MT_WLAN_FUN_CTRL_WLAN_EN = 0x01 // BIT(0)
internal const val MT_WLAN_FUN_CTRL_WLAN_CLK_EN = 0x02 // BIT(1)
internal const val MT_WLAN_FUN_CTRL_WLAN_RESET_RF = 0x04 // BIT(2)
internal const val MT_WLAN_FUN_CTRL_FRC_WL_ANT_SEL = 0x20 // BIT(5)
internal const val MT_CFG_WLAN_MTC_CTRL = 0x0148 // WLAN core power domain (MTCMOS)
internal const val MT_WLAN_MTC_CTRL_MTCMOS_PWR_UP = 0x00000001 // BIT(0)
internal const val MT_WLAN_MTC_CTRL_PWR_ACK = 0x00001000 // BIT(12)
internal const val MT_WLAN_MTC_CTRL_PWR_ACK_S = 0x00002000 // BIT(13)
internal const val MT_WLAN_MTC_CTRL_STATE_UP = 0x10000000 // BIT(28)
internal const val MT_RF_PA_MODE_ADJ0 = 0x1228
internal const val MT_RF_PA_MODE_ADJ1 = 0x122c
internal const val MT_DACCLK_EN_DLY_CFG = 0x1264

internal const val MT_EDCA_CFG_BASE = 0x1300
internal fun mtEdcaCfgAc(n: Int) = MT_EDCA_CFG_BASE + (n shl 2)

internal const val MT_TX_PIN_CFG = 0x1328
internal const val MT_TX_SW_CFG0 = 0x1330
internal const val MT_TX_SW_CFG1 = 0x1334
internal const val MT_TXOP_CTRL_CFG = 0x1340
internal const val MT_TX_RTS_CFG = 0x1344
internal const val MT_TX_TIMEOUT_CFG = 0x1348
internal const val MT_TX_RETRY_CFG = 0x134c
internal const val MT_CCK_PROT_CFG = 0x1364
internal const val MT_OFDM_PROT_CFG = 0x1368
internal const val MT_MM20_PROT_CFG = 0x136c
internal const val MT_GF20_PROT_CFG = 0x1374
internal const val MT_GF40_PROT_CFG = 0x1378
internal const val MT_EXP_ACK_TIME = 0x1380
internal const val MT_TX0_RF_GAIN_CORR = 0x13a0
internal const val MT_TX1_RF_GAIN_CORR = 0x13a4
internal const val MT_TX_ALC_CFG_2 = 0x13a8
internal const val MT_TX_ALC_CFG_3 = 0x13ac
internal const val MT_TX_ALC_CFG_0 = 0x13b0
internal const val MT_TX_ALC_CFG_4 = 0x13c0
internal const val MT_TX_PROT_CFG6 = 0x13e0
internal const val MT_TX_PROT_CFG7 = 0x13e4
internal const val MT_TX_PROT_CFG8 = 0x13e8
internal const val MT_PIFS_TX_CFG = 0x13ec

internal const val MT_RX_FILTR_CFG = 0x1400
internal const val MT_AUTO_RSP_CFG = 0x1404
internal const val MT_LEGACY_BASIC_RATE = 0x1408
internal const val MT_HT_BASIC_RATE = 0x140c
internal const val MT_EXT_CCA_CFG = 0x141c
internal const val MT_PN_PAD_MODE = 0x150c
internal const val MT_TXOP_HLDR_ET = 0x1608

internal const val MT_BBP_AGC_BASE = 0x2300
internal fun mtBbpAgc(n: Int) = MT_BBP_AGC_BASE + (n shl 2)

internal const val MT_WCID_ADDR_BASE = 0x1800
internal fun mtWcidAddr(n: Int) = MT_WCID_ADDR_BASE + n * 8
internal const val MT_WCID_KEY_BASE = 0x8000
internal fun mtWcidKey(n: Int) = MT_WCID_KEY_BASE + n * 32
internal const val MT_WCID_IV_BASE = 0xa000
internal fun mtWcidIv(n: Int) = MT_WCID_IV_BASE + n * 8
internal const val MT_WCID_ATTR_BASE = 0xa800
internal fun mtWcidAttr(n: Int) = MT_WCID_ATTR_BASE + n * 4
internal const val MT_WCID_ATTR_PAIRWISE = 0x01 // BIT(0)
internal const val MT_WCID_ATTR_PKEY_MODE = 0x0e // GENMASK(3, 1)

internal const val MT_SKEY_BASE_0 = 0xac00
internal const val MT_SKEY_BASE_1 = 0xb400
internal const val MT_SKEY_MODE_BASE_0 = 0xb000
internal const val MT_SKEY_MODE_BASE_1 = 0xb3f0

internal const val MT_BEACON_BASE = 0xc000

internal const val MT_MCU_MEMMAP_WLAN = 0x410000

// ---- DMA / MCU message headers ----

internal const val MT_CMD_HDR_LEN = 4

/* TX descriptor info word (802.11 frames to the WLAN port) */
internal const val MT_TXD_INFO_80211 = 0x00080000 // BIT(19)
internal const val MT_TXD_INFO_WIV = 0x01000000 // BIT(24)
internal const val MT_TXD_INFO_QSEL = 0x06000000 // GENMASK(26, 25)
internal const val MT_TXD_INFO_DPORT = 0x38000000 // GENMASK(29, 27)

/* RX info word, first word of every IN transfer */
internal const val MT_RX_FCE_INFO_CMD_SEQ = 0x000f0000 // GENMASK(19, 16)
internal const val MT_RX_FCE_INFO_EVT_TYPE = 0x00f00000 // GENMASK(23, 20)
internal const val MT_RX_FCE_INFO_D_PORT = 0x38000000 // GENMASK(29, 27)

/* MCU command header word */
internal const val MT_MCU_MSG_LEN = 0x0000ffff // GENMASK(15, 0)
internal const val MT_MCU_MSG_CMD_SEQ = 0x000f0000 // GENMASK(19, 16)
internal const val MT_MCU_MSG_CMD_TYPE = 0x07f00000 // GENMASK(26, 20)
internal const val MT_MCU_MSG_PORT = 0x38000000 // GENMASK(29, 27)
internal const val MT_MCU_MSG_TYPE_CMD = 0x40000000 // BIT(30)

/* enum mt76_dma_msg_port */
internal const val MT_WLAN_PORT = 0
internal const val MT_CPU_RX_PORT = 1
internal const val MT_CPU_TX_PORT = 2

/* enum mt76_qsel */
internal const val MT_QSEL_EDCA = 2

/* enum mt76_mcu_cmd */
internal const val MT_CMD_FUN_SET_OP = 1
internal const val MT_CMD_LOAD_CR = 2
internal const val MT_CMD_INIT_GAIN_OP = 3
internal const val MT_CMD_BURST_WRITE = 8
internal const val MT_CMD_LED_MODE_OP = 16
internal const val MT_CMD_POWER_SAVING_OP = 20
internal const val MT_CMD_WOW_FEATURE = 24
internal const val MT_CMD_SWITCH_CHANNEL_OP = 30
internal const val MT_CMD_CALIBRATION_OP = 31

/* enum mt76_mcu_function */
internal const val MT_Q_SELECT = 1

/* enum mt76_mcu_cr_mode */
internal const val MT_RF_BBP_CR = 2

/* enum mt76_mcu_power_mode */
internal const val MT_RADIO_OFF = 0x30
internal const val MT_RADIO_ON = 0x31

/* enum mt76_mcu_calibration */
internal const val MT_MCU_CAL_TEMP_SENSOR = 2
internal const val MT_MCU_CAL_RXDCOC = 3
internal const val MT_MCU_CAL_RC = 4

/* enum mt76_eeprom_mode / mt76_eeprom_field */
internal const val MT_EE_READ = 0
internal const val MT_EE_MAC_ADDR = 0x0004
internal const val MT_EE_XTAL_TRIM_1 = 0x003a
internal const val MT_EE_XTAL_TRIM_2 = 0x009e
internal const val MT_EE_TX_POWER_0_START_2G = 0x0056
internal const val MT_EE_TX_POWER_0_START_5G = 0x0062
internal const val MT_TX_POWER_GROUP_SIZE_5G = 5

/* enum mt76_phy_type, mt76_phy_bandwidth, mt76_cal_channel_group */
internal const val MT_PHY_TYPE_OFDM = 1
internal const val MT_PHY_BW_20 = 0
internal const val MT_PHY_BW_40 = 1
internal const val MT_PHY_BW_80 = 2
internal const val MT_CH_5G_UNII_1 = 1
internal const val MT_CH_5G_UNII_3 = 5

/* enum mt76_cipher_type */
internal const val MT_CIPHER_AES_CCMP = 4

/* RXWI (receive wireless info), 32 bytes, precedes every received frame */
internal const val MT_RXWI_SIZE = 32
internal const val MT_RXINFO_L2PAD = 0x00004000 // BIT(14)
internal const val MT_RXWI_CTL_WCID = 0x000000ff // GENMASK(7, 0)
internal const val MT_RXWI_CTL_MPDU_LEN = 0x3fff0000 // GENMASK(29, 16)
internal const val MT_RXWI_RATE_PHY = 0x0000e000 // GENMASK(15, 13)

/* TXWI (transmit wireless info), 20 bytes, precedes every transmitted frame */
internal const val MT_TXWI_SIZE = 20
internal const val MT_TXWI_FLAGS_TS = 0x0008 // BIT(3)
internal const val MT_TXWI_FLAGS_MPDU_DENSITY = 0x00e0 // GENMASK(7, 5)
internal const val MT_TXWI_ACK_CTL_REQ = 0x01 // BIT(0)
internal const val MT_TXWI_ACK_CTL_NSEQ = 0x02 // BIT(1)

/** struct mt76_fw_header: ilm_len, dlm_len (le32), build_ver, fw_ver (le16), pad[4], build_time[16]. */
internal const val MT_FW_HEADER_SIZE = 32

// ---- Adapter firmware specifics (transport/mt76.h) ----

internal const val NUM_CHANNELS = 12

/** 802.11 management subtype "reserved", used for the adapter's own client commands. */
internal const val WLAN_RESERVED = 0x70

/* LED modes */
internal const val LED_BLINK = 0x00
internal const val LED_ON = 0x01
internal const val LED_OFF = 0x02

/* MCU events (RX info EVT_TYPE) */
internal const val EVT_CMD_DONE = 0x00
internal const val EVT_CMD_RETRY = 0x02
internal const val EVT_BUTTON = 0x04
internal const val EVT_PACKET_RX = 0x0c
internal const val EVT_CLIENT_LOST = 0x0e

/* client commands (payload of WLAN_RESERVED management frames) */
internal const val CLIENT_PAIR_REQ = 0x01
internal const val CLIENT_PAIR_RESP = 0x02
internal const val CLIENT_ENABLE_ENCRYPTION = 0x10

// ---- IEEE 802.11 (values per the standard, as in Linux's linux/ieee80211.h) ----

internal const val ETH_ALEN = 6

internal const val IEEE80211_FCTL_FTYPE = 0x000c
internal const val IEEE80211_FCTL_STYPE = 0x00f0
internal const val IEEE80211_FCTL_TODS = 0x0100
internal const val IEEE80211_FCTL_FROMDS = 0x0200
internal const val IEEE80211_FCTL_PROTECTED = 0x4000
internal const val IEEE80211_FCTL_ORDER = 0x8000

internal const val IEEE80211_FTYPE_MGMT = 0x0000
internal const val IEEE80211_FTYPE_CTL = 0x0004
internal const val IEEE80211_FTYPE_DATA = 0x0008
internal const val IEEE80211_FTYPE_EXT = 0x000c

internal const val IEEE80211_STYPE_ASSOC_REQ = 0x0000
internal const val IEEE80211_STYPE_ASSOC_RESP = 0x0010
internal const val IEEE80211_STYPE_BEACON = 0x0080
internal const val IEEE80211_STYPE_DISASSOC = 0x00a0
internal const val IEEE80211_STYPE_QOS_DATA = 0x0080

/** enum ieee80211_min_mpdu_spacing: 4 usec. */
internal const val IEEE80211_HT_MPDU_DENSITY_4 = 5

/** struct ieee80211_hdr_3addr: frame_control, duration, addr1..3, seq_ctrl. */
internal const val IEEE80211_HDR_3ADDR_LEN = 24
/** struct ieee80211_qos_hdr: the 3-address header plus qos_ctrl. */
internal const val IEEE80211_QOS_HDR_LEN = 26
/** ieee80211_mgmt.u.beacon: timestamp (le64), beacon_int, capab_info. */
internal const val IEEE80211_BEACON_BODY_LEN = 12
/** ieee80211_mgmt.u.assoc_resp: capab_info, status_code, aid. */
internal const val IEEE80211_ASSOC_RESP_BODY_LEN = 6

/**
 * Length of the 802.11 header at the start of [frame] (what Linux's
 * ieee80211_get_hdrlen_from_skb() returns): 0 if the frame is too short for it.
 */
internal fun ieee80211HdrLen(frame: PacketBuffer): Int {
    if (frame.len < 10) return 0
    val fc = frame.le16(0)
    var len = IEEE80211_HDR_3ADDR_LEN
    when (fc and IEEE80211_FCTL_FTYPE) {
        IEEE80211_FTYPE_EXT -> len = 4
        IEEE80211_FTYPE_DATA -> {
            val ds = IEEE80211_FCTL_TODS or IEEE80211_FCTL_FROMDS
            if ((fc and ds) == ds) len = 30
            if ((fc and IEEE80211_STYPE_QOS_DATA) != 0) {
                len += 2
                if ((fc and IEEE80211_FCTL_ORDER) != 0) len += 4
            }
        }
        IEEE80211_FTYPE_MGMT -> if ((fc and IEEE80211_FCTL_ORDER) != 0) len += 4
        IEEE80211_FTYPE_CTL -> len = if ((fc and 0x00e0) == 0x00c0) 10 else 16 // ACK/CTS: 10
    }
    return if (len > frame.len) 0 else len
}

// ---- Errors ----

internal const val EIO = 5
internal const val EINVAL = 22
internal const val ENOSPC = 28
internal const val ETIMEDOUT = 110

/** A failed chip operation; [errno] is the Linux error code the original driver returns. */
internal class Mt76Exception(val errno: Int, message: String) : IOException(message)

// ---- Bit and byte helpers ----

/** FIELD_PREP: shifts [value] into the bits of [mask]. */
internal fun fieldPrep(mask: Int, value: Int): Int = (value shl mask.countTrailingZeroBits()) and mask

/** FIELD_GET: extracts the bits of [mask] from [reg]. */
internal fun fieldGet(mask: Int, reg: Int): Int = (reg and mask) ushr mask.countTrailingZeroBits()

internal fun roundUp4(n: Int) = (n + 3) and 3.inv()

internal fun getLe16(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

internal fun getLe32(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
        ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)

internal fun setLe16(b: ByteArray, off: Int, v: Int) {
    b[off] = v.toByte()
    b[off + 1] = (v ushr 8).toByte()
}

internal fun setLe32(b: ByteArray, off: Int, v: Int) {
    b[off] = v.toByte()
    b[off + 1] = (v ushr 8).toByte()
    b[off + 2] = (v ushr 16).toByte()
    b[off + 3] = (v ushr 24).toByte()
}

internal fun le32Bytes(v: Int) = ByteArray(4).also { setLe32(it, 0, v) }

/** Byte array from int literals (so 0x80..0xff need no casts). */
internal fun bytesOf(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/** True if the 6 bytes at [off] equal [mac]. */
internal fun macEquals(b: ByteArray, off: Int, mac: ByteArray): Boolean {
    for (i in 0 until ETH_ALEN) if (b[off + i] != mac[i]) return false
    return true
}

/** is_valid_ether_addr(): neither multicast nor all zeros. */
internal fun isValidEtherAddr(b: ByteArray, off: Int): Boolean {
    if ((b[off].toInt() and 0x01) != 0) return false
    for (i in 0 until ETH_ALEN) if (b[off + i].toInt() != 0) return true
    return false
}

internal fun macToString(b: ByteArray, off: Int = 0) =
    (0 until ETH_ALEN).joinToString(":") { "%02x".format(b[off + it].toInt() and 0xff) }

/**
 * Writes a TXWI (struct mt76_txwi: flags, rate (le16), ack_ctl, wcid (u8), len_ctl (le16),
 * iv, eiv (le32), aid, txstream, ctl2, pktid (u8)) at [off]; the fields not given stay zero.
 */
internal fun writeTxwi(b: ByteArray, off: Int, flags: Int, rate: Int, ackCtl: Int, wcid: Int, lenCtl: Int) {
    b.fill(0, off, off + MT_TXWI_SIZE)
    setLe16(b, off, flags)
    setLe16(b, off + 2, rate)
    b[off + 4] = ackCtl.toByte()
    b[off + 5] = wcid.toByte()
    setLe16(b, off + 6, lenCtl)
}

/**
 * Writes a 3-address 802.11 header (frame_control, duration (le16), addr1, addr2, addr3,
 * seq_ctrl = 0) at [off].
 */
internal fun writeHdr3Addr(
    b: ByteArray, off: Int, frameControl: Int, duration: Int,
    addr1: ByteArray, addr2: ByteArray, addr3: ByteArray,
) {
    setLe16(b, off, frameControl)
    setLe16(b, off + 2, duration)
    addr1.copyInto(b, off + 4, 0, ETH_ALEN)
    addr2.copyInto(b, off + 10, 0, ETH_ALEN)
    addr3.copyInto(b, off + 16, 0, ETH_ALEN)
    setLe16(b, off + 22, 0)
}

/**
 * The parts of Linux's sk_buff the port needs: a byte array with a data window that can grow at
 * the front (push, into headroom set aside with reserve) and the back (put), and shrink (pull,
 * trim). Bytes added by put/push are zeroed.
 */
internal class PacketBuffer private constructor(val buf: ByteArray, head: Int, len: Int) {
    /** Offset of the first data byte in [buf]. */
    var head = head
        private set
    var len = len
        private set
    val tail: Int get() = head + len

    fun reserve(n: Int) {
        check(len == 0 && head + n <= buf.size)
        head += n
    }

    /** skb_put: appends [n] zero bytes, returns their offset in [buf]. */
    fun put(n: Int): Int {
        val off = tail
        check(off + n <= buf.size) { "PacketBuffer overflow" }
        buf.fill(0, off, off + n)
        len += n
        return off
    }

    /** skb_push: prepends [n] zero bytes, returns their offset in [buf]. */
    fun push(n: Int): Int {
        check(head >= n) { "PacketBuffer underflow" }
        head -= n
        len += n
        buf.fill(0, head, head + n)
        return head
    }

    /** skb_pull: drops [n] bytes from the front. */
    fun pull(n: Int) {
        check(n <= len)
        head += n
        len -= n
    }

    /** skb_trim: shortens the data to [newLen] if it is longer. */
    fun trim(newLen: Int) {
        if (newLen < len) len = newLen
    }

    fun putData(src: ByteArray, off: Int = 0, n: Int = src.size - off) {
        src.copyInto(buf, put(n), off, off + n)
    }

    fun putU8(v: Int) {
        buf[put(1)] = v.toByte()
    }

    fun putLe32(v: Int) = setLe32(buf, put(4), v)

    /** Data byte [i] (relative to [head]), unsigned. */
    operator fun get(i: Int): Int = buf[head + i].toInt() and 0xff
    fun le16(i: Int) = getLe16(buf, head + i)
    fun le32(i: Int) = getLe32(buf, head + i)

    /** The data as an array starting at index 0 (no copy if it already does). */
    fun bytes(): ByteArray = if (head == 0) buf else buf.copyOfRange(head, tail)

    companion object {
        fun alloc(capacity: Int) = PacketBuffer(ByteArray(capacity), 0, 0)
        fun wrap(data: ByteArray) = PacketBuffer(data, 0, data.size)
    }
}
