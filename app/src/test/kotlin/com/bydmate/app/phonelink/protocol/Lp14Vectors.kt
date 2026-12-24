package com.bydmate.app.phonelink.protocol

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Normative LP.14 inputs and derived values (Appendix C). Invented fixtures only.
 *
 * Every hex string below is copied from the contract text; the vector tests recompute each
 * value from the inputs and compare byte for byte.
 */
object Lp14Vectors {
    fun hx(text: String): ByteArray = LinkHex.decodeRequired(text.replace(Regex("\\s+"), ""))

    fun hex(bytes: ByteArray): String = LinkHex.encode(bytes)

    fun sha256OfText(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    val carId: ByteArray get() = hx("000102030405060708090a0b0c0d0e0f")
    val phoneId: ByteArray get() = hx("101112131415161718191a1b1c1d1e1f")
    val dCar: ByteArray get() = hx("47f98adb05b3dead4bf17c513bd944bf69b6fea8fa368b77407b7a87a492609b")
    val dPhone: ByteArray get() = hx("984507707ab87144070875c2f55eb8b9052a9ea79d6b2f6af3972788904e7ff6")
    val nCar: ByteArray get() = hx("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
    val nPhone: ByteArray get() = hx("404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f")
    val a: ByteArray get() = hx("606162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f")
    val b: ByteArray get() = hx("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")

    const val CAR_NAME = "Test Car"
    const val PHONE_NAME = "Test Phone"

    val pkCar: ByteArray get() = hx(
        "047b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf5" +
            "3d7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5bd",
    )
    val pkPhone: ByteArray get() = hx(
        "047902e9029dfdf1000b550f790caa0d8814787e00c6383300f36fddda73a82d" +
            "9db2518f92eced027f5a3da4ca9360c98c09ef650d5342db85468f370a4f0ceb28",
    )
    val commitmentC: ByteArray get() = hx("5c7e58924bd34e7b3530fb256bc6622de86c475fe740a80f729d8a2ed88c789c")
    val sharedZ: ByteArray get() = hx("e62651cded87a17bd065424a1ca973e6dc0101a97bbc1df6773ad141d137538e")
    val transcriptT: ByteArray get() = hx("aa21e8002c5b23b3048f7d08540880e289e78034a52a74d62e4826e7d90a1f42")
    const val SAS = 793548
    const val SAS_DISPLAYED = "793 548"
    const val SAS_U32 = 4123793548L
    val prk: ByteArray get() = hx("cb371033e860c19ec7b5f5ae714d9b3f148d3e4305f694d6e1c76f488a269e12")
    val pairingKeyK: ByteArray get() = hx("906bc1880688b60189d85248d399d2cfc911ae154d60877e63e89a039f36e022")
    val mCar: ByteArray get() = hx("f6f26f207f91dc732c2532860f84f343d04162255748a4b5d5b61303c5d1fa29")
    val mPhone: ByteArray get() = hx("4dd251a143da61fd9f3dd7f044b287420847b93e74e082f9f23dd6b66d8a63ab")
    val proofP: ByteArray get() = hx("51b1df4639479fd56ac4085f62503dc954d5d7a005a66b7e887a5e99db5f4c17")
    val proofQ: ByteArray get() = hx("10c5fee1674ab207c675de0c9fb0402da56f8978cccd0c14ca1f9e254a3eacd3")
    val kCp: ByteArray get() = hx("e4f710f35dde183bebdcfcc77a29641b1ad3ea8a10d668e30f5b200053ca9d73")
    val kPc: ByteArray get() = hx("062c20628cd03b6906b398ea354e58ce3717d1f5298757e890071a73701484de")

    val nonce1: ByteArray get() = hx("000000010000000000000000")
    val nonce2: ByteArray get() = hx("000000020000000000000000")
    val nonce3: ByteArray get() = hx("000000010000000000000001")
    val nonce4: ByteArray get() = hx("000000020000000000000001")
    val nonce5: ByteArray get() = hx("000000020000000000000002")

    val frame1: ByteArray get() = hx(
        "00000098dfc1fdff67aa7fee018371703dc8a44a7c643326646f5b75ebb251af" +
            "b62631fa6fc84996de251c5c39420ac2a955e83e02bea437a657020ddfdc3034" +
            "85100afa847a3405f921db61b3ba39548937de5590365b0d441d930c398d614f" +
            "5fa1db5675e288fba274bdb31eda5f0f3672e7c648400c6235b322d02a283607" +
            "28b0194709bdf8b7398d896f4b9c90b66455d1e22f13e8fe33d3d6a9",
    )
    val frame2: ByteArray get() = hx(
        "00000262d6f8b3bf8fa7268411dde5a91d781548d64a060457ecd72a05768637" +
            "80a8c583aa9115a152ee124ffcb38a49918daad16a7b12564075af2d7979c4d9" +
            "9adfab279a86590329036e44bd85ec9e21b42888a511bf5c9f993801d851ddbf" +
            "aa09a2df284e00c0e9f9013676750fa67cdcc47ed5c745e93ab18a5895b6bb65" +
            "0ce5bab8c096a50a4b7e3bd5adce2923ba85eb39ee32de63e63701fc37246c65" +
            "dd4fcd2dc94340cc62a1a3b98317ccb5c5de93e8c26db2c4086a1bf4b0b1ffd2" +
            "198705977b283d6219b70d9b7eae5c2493ddbbe94181f48e95b77c2939c81d66" +
            "63d7fd86ce2eb08974449f4281afef902208f974b2592ee66cc7aa2a3071c8db" +
            "c4e8f0f9b844e4f2651c37efa860f9c741067f878c524594bb2c909cfe14f313" +
            "2706dbdaad788d33209eeab9fff5dc6cfcf76855cb926901b0271ee91c631352" +
            "058b7a751abdbe45e6f199eb3be91650327ac7ba80eb8c8d307f57720f956a9c" +
            "3075065a1efba395e4f93a09fecaf480be6f6e48e705058806fc312534fc2627" +
            "5ab9946f953a559f50e1ee1a507b71f27b65976bca6ce31a6f231513249e6502" +
            "3763dc19d9e92245e264a63272ca93fd78d57b84a3ea673845bd7f0d5fb0eb27" +
            "17bf39cc81e7ed937ecaf46ad029eace85f11ada27ced085eb52dd71310028fd" +
            "212ea2b1749d4a55de29c876609ae4eeece30f9bdf80dd17b917b4e9f8eb02f9" +
            "18c301730132569530236723a7004ea6df10743f863338f82ad6635fc610c106" +
            "04bc52914e11cb26b63337347d9cef91e2c50314e87e9fddb0fa38dfc238bb19" +
            "beb09ad8b1a363af30fa6c32943f7f4385e327aad2d59f3b5dff5fac3393ea47" +
            "de2872985cc4",
    )
    val frame3: ByteArray get() = hx(
        "000000487ad762e4ffb29b229f63b879885fea8f9b8d0ef4a5af5fb8280edbce" +
            "c620247e0bd9cb8bd06403a7a76eb76e28fa9a6dc309914939ba4309d3476830" +
            "4b2296fbbd2dc8ddb6b35092",
    )
    val frame4: ByteArray get() = hx(
        "000000630b86d74c026f8b2f59d2579ec208d63e66b0ed37a84abe9eb33e4f49" +
            "fca36240a41e4154c38d5cfaa7663251aad2f069a6a540dd656118299fe66318" +
            "71ac18abaf9093760cb5e71b4ca6f1dcfb4e38b42bb34bb895d4ee91982aa0a6" +
            "bf45e00dddbd7b",
    )
    val frame5: ByteArray get() = hx(
        "00000129138a287e2cc3c832121cd9164a918509fc584f5b3979d354281bd47e" +
            "55eb05433c1885f41806754ebf2f137afb6087ac0b3e356c9b56beba05c0a007" +
            "31fc6929d412a782f154b767176a5901d13fe77881a91c6f603fb39777f4e837" +
            "0cdc2c029d0a75c0b3dfe363a355c4a34803e50483629e922b68bd518749a554" +
            "6c687356d7207b3f36c93d27cb78c0d1fa82477f93c79d1915a50be56d0ecad1" +
            "0987c0f232ea80b3a750b6549bde9f0385b3a99d57c83f0ca535277f8d5d925d" +
            "7b529b8435f7042ab7904a6eebe8e79ccf3e68d813bf38b435a89c3e67e6c80a" +
            "63acc0619705f60da579dfe17b0899ad7143ef9b10bc2a0ba1608d74845c8076" +
            "ce88c842a39e9b3f70b7bdce5b99bd991d98b6af6120611f70e005e9411464e2" +
            "06cca6fb77fb50974f36d09adc",
    )
    val authHelloPlainFrame: ByteArray get() = hx(
        "000000747b2274223a22617574685f68656c6c6f222c2270726f746f223a312c" +
            "226361725f6964223a2241414543417751464267634943516f4c4441304f4477" +
            "222c226e6f6e6365223a22594746695932526c5a6d646f615770726247317562" +
            "334278636e4e3064585a3365486c3665337839666e38227d",
    )

    const val PLAINTEXT_1: String =
        "{\"kind\":\"request\",\"id\":1,\"op\":\"session.hello\",\"body\":" +
            "{\"car_app\":\"BYDMate\",\"car_version\":\"3.0.0\",\"proto_minor\":0,\"car_name\":\"Test Car\"}}"
    const val PLAINTEXT_2: String =
        "{\"kind\":\"response\",\"id\":1,\"body\":{\"phone_app\":\"BYDMate Link\"," +
            "\"phone_version\":\"1.0.0\",\"proto_minor\":0,\"android_sdk\":36,\"now_ms\":1797638400000," +
            "\"tz\":\"Europe/Amsterdam\",\"capabilities\":{\"messages\":{\"version\":1,\"state\":\"ready\"}," +
            "\"sms\":{\"version\":1,\"state\":\"ready\"},\"contacts\":{\"version\":1,\"state\":\"ready\"}," +
            "\"calendar\":{\"version\":1,\"state\":\"ready\"},\"calls\":{\"version\":1,\"state\":\"ready\"}," +
            "\"call_log\":{\"version\":1,\"state\":\"needs_permission\",\"missing\":[\"call_log\"]}," +
            "\"call_control\":{\"version\":1,\"state\":\"needs_permission\",\"missing\":[\"answer_calls\"]}}," +
            "\"setup\":{\"auto_start\":true,\"notification_access\":true}}}"
    const val PLAINTEXT_3: String =
        "{\"kind\":\"request\",\"id\":2,\"op\":\"session.ping\",\"body\":{}}"
    const val PLAINTEXT_4: String =
        "{\"kind\":\"response\",\"id\":2,\"body\":{\"now_ms\":1797638430000,\"tz\":\"Europe/Amsterdam\"}}"
    const val plaintext5Json: String =
        "{\"kind\":\"push\",\"op\":\"messages.posted\",\"body\":{\"thread\":{\"thread_id\":\"t-7f3a\"," +
            "\"app\":\"com.whatsapp\",\"app_label\":\"WhatsApp\",\"group\":false,\"title\":\"Zo\u00EB\"," +
            "\"messages\":[{\"ts_ms\":1797638460000,\"from\":\"Zo\u00EB\"," +
            "\"text\":\"Bin gleich da \uD83D\uDC4B \u2013 10 min\"}]," +
            "\"can_reply\":true,\"can_mark_read\":true}}}"
    val plaintext5Hex: ByteArray get() = hx(
        "017b226b696e64223a2270757368222c226f70223a226d657373616765732e70" +
            "6f73746564222c22626f6479223a7b22746872656164223a7b22746872656164" +
            "5f6964223a22742d37663361222c22617070223a22636f6d2e77686174736170" +
            "70222c226170705f6c6162656c223a225768617473417070222c2267726f7570" +
            "223a66616c73652c227469746c65223a225a6fc3ab222c226d65737361676573" +
            "223a5b7b2274735f6d73223a313739373633383436303030302c2266726f6d22" +
            "3a225a6fc3ab222c2274657874223a2242696e20676c6569636820646120f09f" +
            "918b20e28093203130206d696e227d5d2c2263616e5f7265706c79223a747275" +
            "652c2263616e5f6d61726b5f72656164223a747275657d7d7d",
    )

    // SAS edge vector (k = 7).
    val nPhoneK: ByteArray get() = hx("0c637c283a83f3c3eaaf322e76b3f6b11f21c77b5f3604e4db543c72e2b96a74")
    val commitmentCK: ByteArray get() = hx("5f3916ff6cd9bbf1db0a0b610b101de9ba2614f7fd4bd15be4b40f119063fadb")
    val transcriptTK: ByteArray get() = hx("72888b497ecee79bcba6f5b326c5b3c973d8f9b990c29e0d042fe405a3938732")
    const val SAS_U32_K = 3642057768L
    const val SAS_K = 57768
    const val SAS_DISPLAYED_K = "057 768"

    // Padding vectors.
    val paddingD85: ByteArray get() = hx("62574559ea160f63fbe34939f584f8b25c711a2b789460e4b6eb93cbc29c6236")
    val paddingPk85: ByteArray get() = hx(
        "046547079346f7b0fe5deae05e39cdb2e0247512caf8da67cb8affa0ba9ed87b" +
            "6a12fc272472e16ae0c39dbe2a60d5544a29dc66d9e28823adce02789244252e06",
    )
    val paddingZ85: ByteArray get() = hx("00af0a91a60d8b04afe1561f6c42e81fb47b116a79b20c3b36a39639df7567e5")
    val paddingDj6: ByteArray get() = hx("6520fbb6e3595f7f7900be01202c25a269883d23b0622cfeb9b12ac76e7421ca")
    val paddingPkj6: ByteArray get() = hx(
        "04074c618139016b887510e1b95e3ca8b3d024abfb6ec03b84eb20b38d4eb9c9" +
            "2900b83d365c14d5336ea54898d1d2139f7137b7fd9c8d60ea5bb4bf881bd65500",
    )
    val paddingDj287: ByteArray get() = hx("506b17c565d0eafdb76a7436a4d903bbaf7412e2111c25cd1d982c0580d027b3")
    val paddingPkj287: ByteArray get() = hx(
        "0400903ca9eda05037af7f306d966b2d049a5a320ee650e3663670ac8bbea3f9" +
            "3dd2c90e4bcb049e3b91f90fa32a667978cebcd7b7c686570439f1501a3a069c47",
    )

    // Negative public keys (a)-(e).
    val negativeKeys: List<ByteArray> get() = listOf(
        hx(
            "037b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf5" + "3d",
        ),
        hx(
            "7b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf53d" +
                "7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5bd",
        ),
        hx(
            "04ffffffff00000001000000000000000000000000ffffffffffffffffffffff" +
                "ff7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5bd",
        ),
        hx(
            "047b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf5" +
                "3d7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5bc",
        ),
        ByteArray(65).also { it[0] = 0x04.toByte() },
    )

    val pBad: ByteArray get() = hx("50b1df4639479fd56ac4085f62503dc954d5d7a005a66b7e887a5e99db5f4c17")
    val mCarBad: ByteArray get() = hx("f7f26f207f91dc732c2532860f84f343d04162255748a4b5d5b61303c5d1fa29")

    /** The vector `session.hello` response status (plaintext_2 body). */
    fun vectorStatus(): SessionStatus = SessionStatus(
        phoneApp = "BYDMate Link",
        phoneVersion = "1.0.0",
        protoMinor = 0,
        androidSdk = 36,
        nowMs = 1797638400000L,
        tz = "Europe/Amsterdam",
        capabilities = linkedMapOf(
            "messages" to CapabilityInfo(1, CapabilityStatus.READY),
            "sms" to CapabilityInfo(1, CapabilityStatus.READY),
            "contacts" to CapabilityInfo(1, CapabilityStatus.READY),
            "calendar" to CapabilityInfo(1, CapabilityStatus.READY),
            "calls" to CapabilityInfo(1, CapabilityStatus.READY),
            "call_log" to CapabilityInfo(1, CapabilityStatus.NEEDS_PERMISSION, listOf("call_log")),
            "call_control" to CapabilityInfo(1, CapabilityStatus.NEEDS_PERMISSION, listOf("answer_calls")),
        ),
        setup = SetupFlags(autoStart = true, notificationAccess = true),
    )

    fun framed(body: ByteArray, secure: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        val writer = FrameWriter(out)
        if (secure) writer.writeSecureFrame(body) else writer.writePlainFrame(body)
        return out.toByteArray()
    }

    fun secureBodyOf(frame: ByteArray): ByteArray = frame.copyOfRange(4, frame.size)

    fun messagePlaintext(json: String): ByteArray =
        byteArrayOf(0x01) + json.toByteArray(Charsets.UTF_8)
}
