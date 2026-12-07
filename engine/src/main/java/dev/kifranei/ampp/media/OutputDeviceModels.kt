package dev.kifranei.ampp.media

import java.text.Normalizer
import java.util.Locale

/** Known model names, grouped by physical form. Specifications are linked in the test catalogue. */
internal object OutputDeviceModels {
    private val separators = Regex("[^\\p{L}\\p{N}]")
    private fun normalize(value: String): String = separators.replace(
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT), "")

    private fun MutableMap<String, OutputDeviceIcon>.addModels(icon: OutputDeviceIcon, vararg names: String) {
        names.forEach { name ->
            val key = normalize(name)
            check(get(key) == null || get(key) == icon) { "Conflicting output model $name" }
            put(key, icon)
        }
    }

    private val models = buildMap {
        // 华为 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "FreeBuds 2", "HUAWEI FreeBuds 2", "华为 FreeBuds 2", "FreeBuds 2 Pro",
            "HUAWEI FreeBuds 2 Pro", "华为 FreeBuds 2 Pro", "FreeBuds 3", "HUAWEI FreeBuds 3",
            "华为 FreeBuds 3", "FreeBuds 4", "HUAWEI FreeBuds 4", "华为 FreeBuds 4",
            "FreeBuds 4E", "HUAWEI FreeBuds 4E", "华为 FreeBuds 4E", "FreeBuds 5",
            "HUAWEI FreeBuds 5", "华为 FreeBuds 5", "FreeBuds 6", "HUAWEI FreeBuds 6",
            "华为 FreeBuds 6", "FreeBuds 7", "HUAWEI FreeBuds 7", "华为 FreeBuds 7",
            "FreeBuds SE 2", "HUAWEI FreeBuds SE 2", "华为 FreeBuds SE 2", "FreeBuds SE 3",
            "HUAWEI FreeBuds SE 3", "华为 FreeBuds SE 3",
        )
        // 华为 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "FreeBuds", "HUAWEI FreeBuds", "华为 FreeBuds", "FreeBuds Lite",
            "HUAWEI FreeBuds Lite", "华为 FreeBuds Lite", "FreeBuds 3i", "HUAWEI FreeBuds 3i",
            "华为 FreeBuds 3i", "FreeBuds 4i", "HUAWEI FreeBuds 4i", "华为 FreeBuds 4i",
            "FreeBuds 5i", "HUAWEI FreeBuds 5i", "华为 FreeBuds 5i", "FreeBuds 6i",
            "HUAWEI FreeBuds 6i", "华为 FreeBuds 6i", "FreeBuds 7i", "HUAWEI FreeBuds 7i",
            "华为 FreeBuds 7i", "FreeBuds Pro", "HUAWEI FreeBuds Pro", "华为 FreeBuds Pro",
            "FreeBuds Pro 2", "HUAWEI FreeBuds Pro 2", "华为 FreeBuds Pro 2", "FreeBuds Pro 3",
            "HUAWEI FreeBuds Pro 3", "华为 FreeBuds Pro 3", "FreeBuds Pro 4", "HUAWEI FreeBuds Pro 4",
            "华为 FreeBuds Pro 4", "FreeBuds Pro 5", "HUAWEI FreeBuds Pro 5", "华为 FreeBuds Pro 5",
            "FreeBuds SE", "HUAWEI FreeBuds SE", "华为 FreeBuds SE", "FreeBuds SE 4 ANC",
            "HUAWEI FreeBuds SE 4 ANC", "华为 FreeBuds SE 4 ANC", "FreeBuds SE 5 Max", "HUAWEI FreeBuds SE 5 Max",
            "华为 FreeBuds SE 5 Max", "FreeLace", "HUAWEI FreeLace", "华为 FreeLace",
            "FreeLace Pro", "HUAWEI FreeLace Pro", "华为 FreeLace Pro", "FreeLace Pro 2",
            "HUAWEI FreeLace Pro 2", "华为 FreeLace Pro 2",
        )
        // 华为 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "FreeClip", "HUAWEI FreeClip", "华为 FreeClip", "FreeClip 2",
            "HUAWEI FreeClip 2", "华为 FreeClip 2",
        )
        // 华为 · EARHOOK
        addModels(OutputDeviceIcon.EARHOOK,
            "FreeArc", "HUAWEI FreeArc", "华为 FreeArc",
        )
        // 华为 · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "FreeBuds Studio", "HUAWEI FreeBuds Studio", "华为 FreeBuds Studio",
        )
        // 荣耀 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "Earbuds X2", "HONOR Earbuds X2", "HONOR CHOICE Earbuds X2", "HONOR CHOICE MOECEN Earbuds X2",
            "荣耀Earbuds X2", "荣耀亲选Earbuds X2", "荣耀亲选MOECEN Earbuds X2", "Earbuds X5",
            "HONOR Earbuds X5", "HONOR CHOICE Earbuds X5", "HONOR CHOICE MOECEN Earbuds X5", "荣耀Earbuds X5",
            "荣耀亲选Earbuds X5", "荣耀亲选MOECEN Earbuds X5", "Earbuds X6", "HONOR Earbuds X6",
            "HONOR CHOICE Earbuds X6", "HONOR CHOICE MOECEN Earbuds X6", "荣耀Earbuds X6", "荣耀亲选Earbuds X6",
            "荣耀亲选MOECEN Earbuds X6", "Earbuds X7", "HONOR Earbuds X7", "HONOR CHOICE Earbuds X7",
            "HONOR CHOICE MOECEN Earbuds X7", "荣耀Earbuds X7", "荣耀亲选Earbuds X7", "荣耀亲选MOECEN Earbuds X7",
            "Earbuds X8", "HONOR Earbuds X8", "HONOR CHOICE Earbuds X8", "HONOR CHOICE MOECEN Earbuds X8",
            "荣耀Earbuds X8", "荣耀亲选Earbuds X8", "荣耀亲选MOECEN Earbuds X8", "Earbuds X9",
            "HONOR Earbuds X9", "HONOR CHOICE Earbuds X9", "HONOR CHOICE MOECEN Earbuds X9", "荣耀Earbuds X9",
            "荣耀亲选Earbuds X9", "荣耀亲选MOECEN Earbuds X9", "Earbuds A", "HONOR Earbuds A",
            "HONOR CHOICE Earbuds A", "HONOR CHOICE MOECEN Earbuds A", "荣耀Earbuds A", "荣耀亲选Earbuds A",
            "荣耀亲选MOECEN Earbuds A", "Earbuds S", "HONOR Earbuds S", "HONOR CHOICE Earbuds S",
            "HONOR CHOICE MOECEN Earbuds S", "荣耀Earbuds S", "荣耀亲选Earbuds S", "荣耀亲选MOECEN Earbuds S",
            "Earbuds S2", "HONOR Earbuds S2", "HONOR CHOICE Earbuds S2", "HONOR CHOICE MOECEN Earbuds S2",
            "荣耀Earbuds S2", "荣耀亲选Earbuds S2", "荣耀亲选MOECEN Earbuds S2", "Earbuds S3",
            "HONOR Earbuds S3", "HONOR CHOICE Earbuds S3", "HONOR CHOICE MOECEN Earbuds S3", "荣耀Earbuds S3",
            "荣耀亲选Earbuds S3", "荣耀亲选MOECEN Earbuds S3", "Earbuds 5e", "HONOR Earbuds 5e",
            "HONOR CHOICE Earbuds 5e", "HONOR CHOICE MOECEN Earbuds 5e", "荣耀Earbuds 5e", "荣耀亲选Earbuds 5e",
            "荣耀亲选MOECEN Earbuds 5e", "FlyPods", "HONOR FlyPods", "HONOR CHOICE FlyPods",
            "HONOR CHOICE MOECEN FlyPods", "荣耀FlyPods", "荣耀亲选FlyPods", "荣耀亲选MOECEN FlyPods",
            "FlyPods Pro", "HONOR FlyPods Pro", "HONOR CHOICE FlyPods Pro", "HONOR CHOICE MOECEN FlyPods Pro",
            "荣耀FlyPods Pro", "荣耀亲选FlyPods Pro", "荣耀亲选MOECEN FlyPods Pro",
        )
        // 荣耀 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "FlyPods 青春版", "HONOR FlyPods 青春版", "HONOR CHOICE FlyPods 青春版", "HONOR CHOICE MOECEN FlyPods 青春版",
            "荣耀FlyPods 青春版", "荣耀亲选FlyPods 青春版", "荣耀亲选MOECEN FlyPods 青春版", "Earbuds X1",
            "HONOR Earbuds X1", "HONOR CHOICE Earbuds X1", "HONOR CHOICE MOECEN Earbuds X1", "荣耀Earbuds X1",
            "荣耀亲选Earbuds X1", "荣耀亲选MOECEN Earbuds X1", "Earbuds X3", "HONOR Earbuds X3",
            "HONOR CHOICE Earbuds X3", "HONOR CHOICE MOECEN Earbuds X3", "荣耀Earbuds X3", "荣耀亲选Earbuds X3",
            "荣耀亲选MOECEN Earbuds X3", "Earbuds X3i", "HONOR Earbuds X3i", "HONOR CHOICE Earbuds X3i",
            "HONOR CHOICE MOECEN Earbuds X3i", "荣耀Earbuds X3i", "荣耀亲选Earbuds X3i", "荣耀亲选MOECEN Earbuds X3i",
            "Earbuds X5 Pro", "HONOR Earbuds X5 Pro", "HONOR CHOICE Earbuds X5 Pro", "HONOR CHOICE MOECEN Earbuds X5 Pro",
            "荣耀Earbuds X5 Pro", "荣耀亲选Earbuds X5 Pro", "荣耀亲选MOECEN Earbuds X5 Pro", "Earbuds X5s Pro",
            "HONOR Earbuds X5s Pro", "HONOR CHOICE Earbuds X5s Pro", "HONOR CHOICE MOECEN Earbuds X5s Pro", "荣耀Earbuds X5s Pro",
            "荣耀亲选Earbuds X5s Pro", "荣耀亲选MOECEN Earbuds X5s Pro", "Earbuds A Pro", "HONOR Earbuds A Pro",
            "HONOR CHOICE Earbuds A Pro", "HONOR CHOICE MOECEN Earbuds A Pro", "荣耀Earbuds A Pro", "荣耀亲选Earbuds A Pro",
            "荣耀亲选MOECEN Earbuds A Pro", "Earbuds 2 SE", "HONOR Earbuds 2 SE", "HONOR CHOICE Earbuds 2 SE",
            "HONOR CHOICE MOECEN Earbuds 2 SE", "荣耀Earbuds 2 SE", "荣耀亲选Earbuds 2 SE", "荣耀亲选MOECEN Earbuds 2 SE",
            "Earbuds 3 Pro", "HONOR Earbuds 3 Pro", "HONOR CHOICE Earbuds 3 Pro", "HONOR CHOICE MOECEN Earbuds 3 Pro",
            "荣耀Earbuds 3 Pro", "荣耀亲选Earbuds 3 Pro", "荣耀亲选MOECEN Earbuds 3 Pro", "Earbuds 3i",
            "HONOR Earbuds 3i", "HONOR CHOICE Earbuds 3i", "HONOR CHOICE MOECEN Earbuds 3i", "荣耀Earbuds 3i",
            "荣耀亲选Earbuds 3i", "荣耀亲选MOECEN Earbuds 3i", "Earbuds 4", "HONOR Earbuds 4",
            "HONOR CHOICE Earbuds 4", "HONOR CHOICE MOECEN Earbuds 4", "荣耀Earbuds 4", "荣耀亲选Earbuds 4",
            "荣耀亲选MOECEN Earbuds 4", "FlyPods 3", "HONOR FlyPods 3", "HONOR CHOICE FlyPods 3",
            "HONOR CHOICE MOECEN FlyPods 3", "荣耀FlyPods 3", "荣耀亲选FlyPods 3", "荣耀亲选MOECEN FlyPods 3",
        )
        // 荣耀 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "Earbuds Clip", "HONOR Earbuds Clip", "HONOR CHOICE Earbuds Clip", "HONOR CHOICE MOECEN Earbuds Clip",
            "荣耀Earbuds Clip", "荣耀亲选Earbuds Clip", "荣耀亲选MOECEN Earbuds Clip", "Earbuds Clip 2 Pro",
            "HONOR Earbuds Clip 2 Pro", "HONOR CHOICE Earbuds Clip 2 Pro", "HONOR CHOICE MOECEN Earbuds Clip 2 Pro", "荣耀Earbuds Clip 2 Pro",
            "荣耀亲选Earbuds Clip 2 Pro", "荣耀亲选MOECEN Earbuds Clip 2 Pro", "Earbuds耳夹式耳机", "HONOR Earbuds耳夹式耳机",
            "HONOR CHOICE Earbuds耳夹式耳机", "HONOR CHOICE MOECEN Earbuds耳夹式耳机", "荣耀Earbuds耳夹式耳机", "荣耀亲选Earbuds耳夹式耳机",
            "荣耀亲选MOECEN Earbuds耳夹式耳机", "Earbuds耳夹式耳机Pro", "HONOR Earbuds耳夹式耳机Pro", "HONOR CHOICE Earbuds耳夹式耳机Pro",
            "HONOR CHOICE MOECEN Earbuds耳夹式耳机Pro", "荣耀Earbuds耳夹式耳机Pro", "荣耀亲选Earbuds耳夹式耳机Pro", "荣耀亲选MOECEN Earbuds耳夹式耳机Pro",
            "LCHSE耳夹式耳机", "HONOR LCHSE耳夹式耳机", "HONOR CHOICE LCHSE耳夹式耳机", "HONOR CHOICE MOECEN LCHSE耳夹式耳机",
            "荣耀LCHSE耳夹式耳机", "荣耀亲选LCHSE耳夹式耳机", "荣耀亲选MOECEN LCHSE耳夹式耳机", "LCHSE耳夹式耳机2Pro",
            "HONOR LCHSE耳夹式耳机2Pro", "HONOR CHOICE LCHSE耳夹式耳机2Pro", "HONOR CHOICE MOECEN LCHSE耳夹式耳机2Pro", "荣耀LCHSE耳夹式耳机2Pro",
            "荣耀亲选LCHSE耳夹式耳机2Pro", "荣耀亲选MOECEN LCHSE耳夹式耳机2Pro",
        )
        // 小米 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "Xiaomi Buds 4", "小米 Buds 4", "Mi Buds 4", "Xiaomi Buds 5",
            "小米 Buds 5", "Mi Buds 5", "Xiaomi Buds 6", "小米 Buds 6",
            "Mi Buds 6", "Xiaomi Air 5", "小米 Air 5", "Mi Air 5",
            "Xiaomi Air3 SE", "小米 Air3 SE", "Mi Air3 SE", "小米 Air4 SE",
            "Mi Air 2", "小米 Air 2", "Mi Air 2s", "小米 Air 2s",
            "Mi Air 2 SE", "小米 Air 2 SE", "Air 2", "Air 2s",
        )
        // 小米 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "Xiaomi Buds 3", "小米 Buds 3", "Mi Buds 3", "Xiaomi Buds 3 Pro",
            "小米 Buds 3 Pro", "Mi Buds 3 Pro", "Xiaomi Buds 3T Pro", "小米 Buds 3T Pro",
            "Mi Buds 3T Pro", "Xiaomi Buds 4 Pro", "小米 Buds 4 Pro", "Mi Buds 4 Pro",
            "Xiaomi Buds 5 Pro", "小米 Buds 5 Pro", "Mi Buds 5 Pro", "Xiaomi Buds 5 Pro Wi-Fi",
            "小米 Buds 5 Pro Wi-Fi", "Mi Buds 5 Pro Wi-Fi", "FlipBuds Pro", "Mi Air 2 Pro",
            "小米 Air 2 Pro",
        )
        // 小米 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "Xiaomi Clip", "小米 Clip", "Mi Clip", "Xiaomi ClipBuds",
            "小米 ClipBuds", "Mi ClipBuds", "Xiaomi耳夹式耳机", "小米耳夹式耳机",
            "REDMI Clip Neo",
        )
        // 小米 · EARHOOK
        addModels(OutputDeviceIcon.EARHOOK,
            "Xiaomi开放式耳机", "Xiaomi开放式耳机Pro", "小米开放式耳机", "小米开放式耳机Pro",
            "Xiaomi OpenWear Stereo", "小米 OpenWear Stereo", "Mi OpenWear Stereo", "Xiaomi OpenWear Stereo Pro",
            "小米 OpenWear Stereo Pro", "Mi OpenWear Stereo Pro", "Xiaomi骨传导耳机2", "小米骨传导耳机",
        )
        // 小米 · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "REDMI头戴降噪耳机", "小米头戴式蓝牙耳机", "Mi Bluetooth Headphones", "小米 Bluetooth Headphones",
        )
        // Redmi · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "Redmi Buds 3", "红米 Buds 3", "小米Redmi Buds 3", "Redmi Buds 4 Lite",
            "红米 Buds 4 Lite", "小米Redmi Buds 4 Lite", "Redmi Buds 4 活力版", "红米 Buds 4 活力版",
            "小米Redmi Buds 4 活力版", "Redmi Buds 6 Active", "红米 Buds 6 Active", "小米Redmi Buds 6 Active",
            "Redmi Buds 6 活力版", "红米 Buds 6 活力版", "小米Redmi Buds 6 活力版", "Redmi Buds 6S",
            "红米 Buds 6S", "小米Redmi Buds 6S", "Redmi Buds 7S", "红米 Buds 7S",
            "小米Redmi Buds 7S", "Redmi Buds 8 Active", "红米 Buds 8 Active", "小米Redmi Buds 8 Active",
            "Redmi Buds 8 活力版", "红米 Buds 8 活力版", "小米Redmi Buds 8 活力版", "Redmi Buds 8S",
            "红米 Buds 8S", "小米Redmi Buds 8S",
        )
        // Redmi · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "Redmi AirDots", "红米 AirDots", "小米Redmi AirDots", "Redmi AirDots S",
            "红米 AirDots S", "小米Redmi AirDots S", "Redmi AirDots 2", "红米 AirDots 2",
            "小米Redmi AirDots 2", "Redmi AirDots 3", "红米 AirDots 3", "小米Redmi AirDots 3",
            "Redmi AirDots 3 Pro", "红米 AirDots 3 Pro", "小米Redmi AirDots 3 Pro", "Redmi Earbuds 3 Pro",
            "红米 Earbuds 3 Pro", "小米Redmi Earbuds 3 Pro", "Redmi Buds 3 Pro", "红米 Buds 3 Pro",
            "小米Redmi Buds 3 Pro", "Redmi Buds 4", "红米 Buds 4", "小米Redmi Buds 4",
            "Redmi Buds 4 Pro", "红米 Buds 4 Pro", "小米Redmi Buds 4 Pro", "Redmi Buds 5",
            "红米 Buds 5", "小米Redmi Buds 5", "Redmi Buds 5 Pro", "红米 Buds 5 Pro",
            "小米Redmi Buds 5 Pro", "Redmi Buds 5C", "红米 Buds 5C", "小米Redmi Buds 5C",
            "Redmi Buds 6", "红米 Buds 6", "小米Redmi Buds 6", "Redmi Buds 6 Pro",
            "红米 Buds 6 Pro", "小米Redmi Buds 6 Pro", "Redmi Buds 6 Lite", "红米 Buds 6 Lite",
            "小米Redmi Buds 6 Lite", "Redmi Buds 6 青春版", "红米 Buds 6 青春版", "小米Redmi Buds 6 青春版",
            "Redmi Buds 6 Play", "红米 Buds 6 Play", "小米Redmi Buds 6 Play", "Redmi Buds 8",
            "红米 Buds 8", "小米Redmi Buds 8", "Redmi Buds 8 Pro", "红米 Buds 8 Pro",
            "小米Redmi Buds 8 Pro", "Redmi Buds 8 Lite", "红米 Buds 8 Lite", "小米Redmi Buds 8 Lite",
            "Redmi Buds 8 青春版", "红米 Buds 8 青春版", "小米Redmi Buds 8 青春版",
        )
        // OPPO · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "Enco Air", "OPPO Enco Air", "Enco Air2", "OPPO Enco Air2",
            "Enco Air2新声版", "OPPO Enco Air2新声版", "Enco Air3", "OPPO Enco Air3",
            "Enco Air3i", "OPPO Enco Air3i", "Enco Air3s", "OPPO Enco Air3s",
            "Enco Air4新声版", "OPPO Enco Air4新声版", "Enco Air5s", "OPPO Enco Air5s",
            "Enco R", "OPPO Enco R", "Enco R2", "OPPO Enco R2",
            "Enco R3", "OPPO Enco R3", "Enco R4", "OPPO Enco R4",
            "Enco Play", "OPPO Enco Play", "Enco Free", "OPPO Enco Free",
        )
        // OPPO · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "Enco Air2i", "OPPO Enco Air2i", "Enco Air2 Pro", "OPPO Enco Air2 Pro",
            "Enco Air3 Pro", "OPPO Enco Air3 Pro", "Enco Air4", "OPPO Enco Air4",
            "Enco Air4 Pro", "OPPO Enco Air4 Pro", "Enco Air4i", "OPPO Enco Air4i",
            "Enco Air5", "OPPO Enco Air5", "Enco Air5 Pro", "OPPO Enco Air5 Pro",
            "Enco X", "OPPO Enco X", "Enco X2", "OPPO Enco X2",
            "Enco X3", "OPPO Enco X3", "Enco X3i", "OPPO Enco X3i",
            "Enco X3s", "OPPO Enco X3s", "Enco X4", "OPPO Enco X4",
            "Enco Free2", "OPPO Enco Free2", "Enco Free2i", "OPPO Enco Free2i",
            "Enco Free3", "OPPO Enco Free3", "Enco Free4", "OPPO Enco Free4",
            "Enco Buds", "OPPO Enco Buds", "Enco Buds2", "OPPO Enco Buds2",
            "Enco Buds2 Pro", "OPPO Enco Buds2 Pro", "Enco Buds3", "OPPO Enco Buds3",
            "Enco Buds3 Pro", "OPPO Enco Buds3 Pro", "Enco Buds3s", "OPPO Enco Buds3s",
            "Enco R Pro", "OPPO Enco R Pro", "Enco R3 Pro", "OPPO Enco R3 Pro",
            "Enco W11", "OPPO Enco W11", "Enco W31", "OPPO Enco W31",
            "Enco W31 Lite", "OPPO Enco W31 Lite", "Enco W51", "OPPO Enco W51",
            "Enco M31", "OPPO Enco M31", "Enco M32", "OPPO Enco M32",
            "Enco M33", "OPPO Enco M33", "O-Free", "OPPO O-Free",
            "Enco Air4s", "OPPO Enco Air4s",
        )
        // OPPO · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "Enco Clip", "OPPO Enco Clip", "Enco Clip2", "OPPO Enco Clip2",
        )
        // 一加 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "OnePlus Buds", "一加 Buds", "OnePlus Nord Buds CE", "一加 Nord Buds CE",
        )
        // 一加 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "OnePlus Buds Z", "一加 Buds Z", "OnePlus Buds Z2", "一加 Buds Z2",
            "OnePlus Buds Pro", "一加 Buds Pro", "OnePlus Buds Pro 2", "一加 Buds Pro 2",
            "OnePlus Buds Pro 2R", "一加 Buds Pro 2R", "OnePlus Buds Pro 3", "一加 Buds Pro 3",
            "OnePlus Buds Pro 4", "一加 Buds Pro 4", "OnePlus Buds 3", "一加 Buds 3",
            "OnePlus Buds 3V", "一加 Buds 3V", "OnePlus Buds 4", "一加 Buds 4",
            "OnePlus Buds Ace", "一加 Buds Ace", "OnePlus Buds Ace 2", "一加 Buds Ace 2",
            "OnePlus Buds Ace 3", "一加 Buds Ace 3", "OnePlus Buds N", "一加 Buds N",
            "OnePlus Buds V", "一加 Buds V", "OnePlus Nord Buds", "一加 Nord Buds",
            "OnePlus Nord Buds 2", "一加 Nord Buds 2", "OnePlus Nord Buds 2r", "一加 Nord Buds 2r",
            "OnePlus Nord Buds 3", "一加 Nord Buds 3", "OnePlus Nord Buds 3 Pro", "一加 Nord Buds 3 Pro",
            "OnePlus Nord Buds 3r", "一加 Nord Buds 3r", "OnePlus Nord Buds 4", "一加 Nord Buds 4",
            "OnePlus Nord Buds 4 Pro", "一加 Nord Buds 4 Pro", "OnePlus Bullets Wireless", "一加 Bullets Wireless",
            "OnePlus Bullets Wireless 2", "一加 Bullets Wireless 2", "OnePlus Bullets Wireless Z", "一加 Bullets Wireless Z",
            "OnePlus Bullets Wireless Z2", "一加 Bullets Wireless Z2", "OnePlus Bullets Wireless Z2 ANC", "一加 Bullets Wireless Z2 ANC",
            "OnePlus Bullets Wireless Z3", "一加 Bullets Wireless Z3",
        )
        // 一加 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "OnePlus Buds Clip", "一加 Buds Clip",
        )
        // realme · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "realme Buds Air", "真我 Buds Air", "realme Buds Air Neo", "真我 Buds Air Neo",
        )
        // realme · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "realme Buds Air Pro", "真我 Buds Air Pro", "realme Buds Air 2", "真我 Buds Air 2",
            "realme Buds Air 2 Neo", "真我 Buds Air 2 Neo", "realme Buds Air 3", "真我 Buds Air 3",
            "realme Buds Air 3 Neo", "真我 Buds Air 3 Neo", "realme Buds Air 3S", "真我 Buds Air 3S",
            "realme Buds Air 5", "真我 Buds Air 5", "realme Buds Air 5 Pro", "真我 Buds Air 5 Pro",
            "realme Buds Air 6", "真我 Buds Air 6", "realme Buds Air 6 Pro", "真我 Buds Air 6 Pro",
            "realme Buds Air 7", "真我 Buds Air 7", "realme Buds Air 7 Pro", "真我 Buds Air 7 Pro",
            "realme Buds Air 8", "真我 Buds Air 8", "realme Buds Air 8 Pro", "真我 Buds Air 8 Pro",
            "realme Buds T01", "真我 Buds T01", "realme Buds T100", "真我 Buds T100",
            "realme Buds T110", "真我 Buds T110", "realme Buds T200", "真我 Buds T200",
            "realme Buds T200 Lite", "真我 Buds T200 Lite", "realme Buds T200x", "真我 Buds T200x",
            "realme Buds T300", "真我 Buds T300", "realme Buds T310", "真我 Buds T310",
            "realme Buds T500", "真我 Buds T500", "realme Buds T500 Pro", "真我 Buds T500 Pro",
            "realme Buds Q", "真我 Buds Q", "realme Buds Q2", "真我 Buds Q2",
            "realme Buds Q2s", "真我 Buds Q2s", "realme Buds N1", "真我 Buds N1",
            "realme Buds N1 Pro", "真我 Buds N1 Pro", "realme Buds Wireless 2", "真我 Buds Wireless 2",
            "realme Buds Wireless 2 Neo", "真我 Buds Wireless 2 Neo", "realme Buds Wireless 2S", "真我 Buds Wireless 2S",
            "realme Buds Wireless 3", "真我 Buds Wireless 3", "realme Buds Wireless 3 Neo", "真我 Buds Wireless 3 Neo",
            "realme Buds Wireless 5 ANC", "真我 Buds Wireless 5 ANC",
        )
        // realme · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "realme Buds Clip", "真我 Buds Clip",
        )
        // vivo · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "vivo TWS", "vivo TWS Neo", "vivo TWS Air", "vivo TWS Air Pro",
            "vivo TWS Air2", "vivo TWS Air3",
        )
        // vivo · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "vivo TWS 2", "vivo TWS 2e", "vivo TWS 3", "vivo TWS 3 Pro",
            "vivo TWS 3e", "vivo TWS 4", "vivo TWS 4 Hi-Fi", "vivo TWS 4e",
            "vivo Buds Pro",
        )
        // vivo · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "vivo Buds Clip",
        )
        // iQOO · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "iQOO TWS Air", "iQOO TWS Air Pro", "iQOO TWS Air2", "iQOO TWS Air2 Pro",
            "iQOO TWS Air3",
        )
        // iQOO · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "iQOO TWS 1", "iQOO TWS 1e", "iQOO TWS 2", "iQOO TWS 2e",
        )
        // 漫步者 · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "EDIFIER W800BT", "漫步者 W800BT", "W800BT", "EDIFIER W800BT Plus",
            "漫步者 W800BT Plus", "W800BT Plus", "EDIFIER W800BT Pro", "漫步者 W800BT Pro",
            "W800BT Pro", "EDIFIER W800BT SE", "漫步者 W800BT SE", "W800BT SE",
            "EDIFIER W820NB", "漫步者 W820NB", "W820NB", "EDIFIER W820NB Plus",
            "漫步者 W820NB Plus", "W820NB Plus", "EDIFIER W820NB Plus Gen2", "漫步者 W820NB Plus Gen2",
            "W820NB Plus Gen2", "EDIFIER W830NB", "漫步者 W830NB", "W830NB",
            "EDIFIER WH950NB", "漫步者 WH950NB", "WH950NB", "EDIFIER STAX SPIRIT S3",
            "漫步者 STAX SPIRIT S3", "STAX SPIRIT S3", "EDIFIER STAX SPIRIT S5", "漫步者 STAX SPIRIT S5",
            "STAX SPIRIT S5",
        )
        // 漫步者 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "EDIFIER NeoBuds Pro", "漫步者 NeoBuds Pro", "NeoBuds Pro", "EDIFIER NeoBuds Pro 2",
            "漫步者 NeoBuds Pro 2", "NeoBuds Pro 2", "EDIFIER NeoBuds Plus", "漫步者 NeoBuds Plus",
            "NeoBuds Plus", "EDIFIER NeoBuds Planar", "漫步者 NeoBuds Planar", "NeoBuds Planar",
            "EDIFIER TWS NB2", "漫步者 TWS NB2", "TWS NB2", "EDIFIER TWS NB2 Pro",
            "漫步者 TWS NB2 Pro", "TWS NB2 Pro", "EDIFIER W240TN", "漫步者 W240TN",
            "W240TN", "EDIFIER X3", "漫步者 X3", "X3",
            "EDIFIER X3s", "漫步者 X3s", "X3s", "EDIFIER X3 Air",
            "漫步者 X3 Air", "X3 Air", "EDIFIER X5", "漫步者 X5",
            "X5", "EDIFIER X5 Pro", "漫步者 X5 Pro", "X5 Pro",
            "EDIFIER LolliPods Pro", "漫步者 LolliPods Pro", "LolliPods Pro", "EDIFIER Lolli3 ANC",
            "漫步者 Lolli3 ANC", "Lolli3 ANC",
        )
        // 漫步者 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "EDIFIER LolliPods", "漫步者 LolliPods", "LolliPods", "EDIFIER LolliPods Plus",
            "漫步者 LolliPods Plus", "LolliPods Plus", "EDIFIER LolliPods Mini", "漫步者 LolliPods Mini",
            "LolliPods Mini", "EDIFIER Lolli2", "漫步者 Lolli2", "Lolli2",
            "EDIFIER Lolli3", "漫步者 Lolli3", "Lolli3", "EDIFIER Lolli3 Pro",
            "漫步者 Lolli3 Pro", "Lolli3 Pro", "EDIFIER Lolli4", "漫步者 Lolli4",
            "Lolli4", "EDIFIER Lolli4 ANC", "漫步者 Lolli4 ANC", "Lolli4 ANC",
            "花再 Zero Air",
        )
        // 漫步者 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "EDIFIER LolliClip", "漫步者 LolliClip", "LolliClip", "EDIFIER LolliClip SE",
            "漫步者 LolliClip SE", "LolliClip SE", "EDIFIER Comfo Clip", "漫步者 Comfo Clip",
            "Comfo Clip", "EDIFIER Comfo Clip Q2", "漫步者 Comfo Clip Q2", "Comfo Clip Q2",
            "花再 Zero Clip", "花再 X Clip",
        )
        // 声阔 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "soundcore Liberty 3 Pro", "声阔 Liberty 3 Pro", "Anker Soundcore Liberty 3 Pro", "soundcore Liberty 4",
            "声阔 Liberty 4", "Anker Soundcore Liberty 4", "soundcore Liberty 4 NC", "声阔 Liberty 4 NC",
            "Anker Soundcore Liberty 4 NC", "soundcore Liberty 4 Pro", "声阔 Liberty 4 Pro", "Anker Soundcore Liberty 4 Pro",
            "soundcore Liberty 5", "声阔 Liberty 5", "Anker Soundcore Liberty 5", "soundcore Life P2",
            "声阔 Life P2", "Anker Soundcore Life P2", "soundcore Life P3", "声阔 Life P3",
            "Anker Soundcore Life P3", "soundcore P20i", "声阔 P20i", "Anker Soundcore P20i",
            "soundcore R50i", "声阔 R50i", "Anker Soundcore R50i",
        )
        // 声阔 · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "soundcore Life Q20", "声阔 Life Q20", "Anker Soundcore Life Q20", "soundcore Life Q30",
            "声阔 Life Q30", "Anker Soundcore Life Q30", "soundcore Life Q35", "声阔 Life Q35",
            "Anker Soundcore Life Q35", "soundcore Space One", "声阔 Space One", "Anker Soundcore Space One",
            "soundcore Space Q45", "声阔 Space Q45", "Anker Soundcore Space Q45", "soundcore Q20i",
            "声阔 Q20i", "Anker Soundcore Q20i",
        )
        // 声阔 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "soundcore C30i", "声阔 C30i", "Anker Soundcore C30i", "soundcore C40i",
            "声阔 C40i", "Anker Soundcore C40i", "soundcore C50i", "声阔 C50i",
            "Anker Soundcore C50i", "soundcore AeroClip", "声阔 AeroClip", "Anker Soundcore AeroClip",
            "soundcore AeroClip 2", "声阔 AeroClip 2", "Anker Soundcore AeroClip 2",
        )
        // 声阔 · EARHOOK
        addModels(OutputDeviceIcon.EARHOOK,
            "soundcore AeroFit", "声阔 AeroFit", "Anker Soundcore AeroFit", "soundcore AeroFit Pro",
            "声阔 AeroFit Pro", "Anker Soundcore AeroFit Pro", "soundcore AeroFit 2", "声阔 AeroFit 2",
            "Anker Soundcore AeroFit 2",
        )
        // 其他国内 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "Baseus MC1", "倍思 MC1", "Baseus MC1 Pro", "倍思 MC1 Pro",
            "SOUNDPEATS PearlClip Pro", "泥炭 PearlClip Pro", "SOUNDPEATS Pop Clip", "泥炭 Pop Clip",
            "SOUNDPEATS Clip1", "泥炭 Clip1", "EarFun Clip", "EarFun Clip 2",
            "QCY Crossky C30", "QCY Crossky C50", "SHOKZ OpenDots ONE", "韶音 OpenDots ONE",
            "SHOKZ OpenDots 2", "韶音 OpenDots 2",
        )
        // 其他国内 · EARHOOK
        addModels(OutputDeviceIcon.EARHOOK,
            "SHOKZ OpenFit", "韶音 OpenFit", "SHOKZ OpenFit Air", "韶音 OpenFit Air",
            "SHOKZ OpenFit 2", "韶音 OpenFit 2", "SHOKZ OpenRun", "韶音 OpenRun",
            "SHOKZ OpenRun Pro", "韶音 OpenRun Pro", "SHOKZ OpenRun Pro 2", "韶音 OpenRun Pro 2",
            "SHOKZ OpenMove", "韶音 OpenMove", "SHOKZ OpenSwim", "韶音 OpenSwim",
        )
        // 索尼 · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "WH-1000XM2", "SONY WH-1000XM2", "索尼 WH-1000XM2", "WH-1000XM3",
            "SONY WH-1000XM3", "索尼 WH-1000XM3", "WH-1000XM4", "SONY WH-1000XM4",
            "索尼 WH-1000XM4", "WH-1000XM5", "SONY WH-1000XM5", "索尼 WH-1000XM5",
            "WH-1000XM6", "SONY WH-1000XM6", "索尼 WH-1000XM6", "WH-CH510",
            "SONY WH-CH510", "索尼 WH-CH510", "WH-CH520", "SONY WH-CH520",
            "索尼 WH-CH520", "WH-CH700N", "SONY WH-CH700N", "索尼 WH-CH700N",
            "WH-CH710N", "SONY WH-CH710N", "索尼 WH-CH710N", "WH-CH720N",
            "SONY WH-CH720N", "索尼 WH-CH720N", "WH-H900N", "SONY WH-H900N",
            "索尼 WH-H900N", "WH-H910N", "SONY WH-H910N", "索尼 WH-H910N",
            "WH-XB700", "SONY WH-XB700", "索尼 WH-XB700", "WH-XB900N",
            "SONY WH-XB900N", "索尼 WH-XB900N", "WH-XB910N", "SONY WH-XB910N",
            "索尼 WH-XB910N", "ULT WEAR", "SONY ULT WEAR", "索尼 ULT WEAR",
            "WH-ULT900N", "SONY WH-ULT900N", "索尼 WH-ULT900N",
        )
        // 索尼 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "WF-1000XM3", "SONY WF-1000XM3", "索尼 WF-1000XM3", "WF-1000XM4",
            "SONY WF-1000XM4", "索尼 WF-1000XM4", "WF-1000XM5", "SONY WF-1000XM5",
            "索尼 WF-1000XM5", "WF-1000XM6", "SONY WF-1000XM6", "索尼 WF-1000XM6",
            "WF-C500", "SONY WF-C500", "索尼 WF-C500", "WF-C510",
            "SONY WF-C510", "索尼 WF-C510", "WF-C700N", "SONY WF-C700N",
            "索尼 WF-C700N", "WF-C710N", "SONY WF-C710N", "索尼 WF-C710N",
            "LinkBuds S", "SONY LinkBuds S", "索尼 LinkBuds S", "LinkBuds Fit",
            "SONY LinkBuds Fit", "索尼 LinkBuds Fit", "WF-LS900N", "SONY WF-LS900N",
            "索尼 WF-LS900N", "WF-LS910N", "SONY WF-LS910N", "索尼 WF-LS910N",
        )
        // 索尼 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "LinkBuds", "SONY LinkBuds", "索尼 LinkBuds", "LinkBuds Open",
            "SONY LinkBuds Open", "索尼 LinkBuds Open", "WF-L900", "SONY WF-L900",
            "索尼 WF-L900", "WF-L910", "SONY WF-L910", "索尼 WF-L910",
        )
        // 索尼 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "LinkBuds Clip", "SONY LinkBuds Clip", "索尼 LinkBuds Clip",
        )
        // Beats · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "Beats Studio Buds", "Beats Solo Buds", "Beats Fit Pro", "Beats Flex",
            "Beats X",
        )
        // Beats · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "Beats Studio", "Beats Studio 2", "Beats Studio 3", "Beats Studio Pro",
            "Beats Solo", "Beats Solo 2", "Beats Solo 3", "Beats Solo 4",
            "Beats Solo Pro", "Beats EP",
        )
        // Beats · EARHOOK
        addModels(OutputDeviceIcon.EARHOOK,
            "Powerbeats", "Powerbeats 2", "Powerbeats 3", "Powerbeats Pro",
            "Powerbeats Pro 2",
        )
        // Apple · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "AirPods Pro", "AirPods Pro 2", "AirPods Pro 3",
        )
        // Apple · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "AirPods", "AirPods 2", "AirPods 3", "AirPods 4",
        )
        // Apple · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "AirPods Max", "AirPods Max 2",
        )
        // Apple · WIRED
        addModels(OutputDeviceIcon.WIRED,
            "EarPods",
        )
        // 其他国外 · EARCLIP
        addModels(OutputDeviceIcon.EARCLIP,
            "Bose Ultra Open Earbuds",
        )
        // 其他国外 · IN_EAR
        addModels(OutputDeviceIcon.IN_EAR,
            "Bose QuietComfort Earbuds", "Bose QuietComfort Earbuds II", "Bose QuietComfort Ultra Earbuds", "Galaxy Buds",
            "Galaxy Buds Pro", "Galaxy Buds 2", "Galaxy Buds 2 Pro", "Galaxy Buds FE",
            "Galaxy Buds 3 Pro",
        )
        // 其他国外 · EARBUDS
        addModels(OutputDeviceIcon.EARBUDS,
            "Galaxy Buds Live", "Galaxy Buds 3",
        )
        // 其他国外 · OVER_EAR
        addModels(OutputDeviceIcon.OVER_EAR,
            "Bose QuietComfort 35", "Bose QuietComfort 45", "Bose QC45", "Bose QuietComfort Headphones",
            "Bose QuietComfort Ultra Headphones", "Sennheiser Momentum 4",
        )
        // Current domestic generations verified in the linked catalogue.
        addModels(OutputDeviceIcon.IN_EAR,
            "FreeBuds Neo", "HUAWEI FreeBuds Neo", "华为 FreeBuds Neo",
            "vivo TWS 3i", "vivo TWS 5", "vivo TWS 5 Hi-Fi", "vivo TWS 5 Pro", "vivo TWS 5e",
            "iQOO TWS 5", "iQOO TWS 5i", "iQOO TWS 5e",
        )
        addModels(OutputDeviceIcon.EARBUDS, "iQOO TWS Air3 Pro", "vivo TWS Air3 Pro")
    }
    // Longest names win. A known base model cannot swallow an unknown ASCII model suffix.
    // Short ambiguous names such as "Air 2" are accepted only as an exact device name.
    private val embeddedModel = Regex(models.keys.filter { it !in setOf("air2", "air2s") }.sortedByDescending(String::length)
        .joinToString("|", prefix = "(?:", postfix = ")(?![a-z0-9])") { Regex.escape(it) })

    fun icon(names: List<String>): OutputDeviceIcon? {
        val normalized = names.map(::normalize)
        normalized.forEach { name ->
            models[name]?.let { return it }
            embeddedModel.find(name)?.value?.let { return models.getValue(it) }
        }
        // Generic descriptions apply only after every available name was checked for a known model.
        val description = normalized.joinToString(" ")
        return when {
            "耳夹" in description || "耳夾" in description -> OutputDeviceIcon.EARCLIP
            "头戴" in description || "頭戴" in description -> OutputDeviceIcon.OVER_EAR
            "耳挂" in description || "耳掛" in description || "骨传导" in description || "骨傳導" in description -> OutputDeviceIcon.EARHOOK
            "半入耳" in description || "平头" in description || "平頭" in description -> OutputDeviceIcon.EARBUDS
            "入耳" in description -> OutputDeviceIcon.IN_EAR
            else -> null
        }
    }
}
