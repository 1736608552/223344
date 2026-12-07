package org.moontechlab.selenetv.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.moontechlab.selenetv.service.MasterPlaylist

/**
 * v2.9.9 回归：TV 端的 master 判定**不得**被 `#EXT-X-MEDIA-SEQUENCE` 触发。
 *
 * 背景（手机端 v2.9.8 → v2.9.9 的真 bug）
 * ---------------------------------------------------------------------------
 * 手机端 Dart 代理判「这份文件是不是 master」用的是
 *     `contains('#EXT-X-STREAM-INF') || contains('#EXT-X-MEDIA')`
 * 而**任何 media playlist 都必然含 `#EXT-X-MEDIA-SEQUENCE:0`**，
 * `contains('#EXT-X-MEDIA')` 直接命中 → 整份叶子清单被判成 master
 * → 569 条 `.ts` 全部包成 `/m.m3u8` → 每片都要走一遍「探 8 字节发现不是
 * `#EXTM3U` 再降级中继」，缓存与预取全程空转。实机表现是「能播，但满屏
 * `非 m3u8 内容，按媒体中继`」。
 *
 * TV 端为什么没中
 * ---------------------------------------------------------------------------
 * TV 有两套独立判定，**都只认 `#EXT-X-STREAM-INF`，不含 `MEDIA`**：
 *   · `proxy/HlsBestVariant.isMaster`    —— FastStreamProxy 给裸 URI 分流时用
 *   · `service/MasterPlaylist.isMaster`  —— 测速展开 / 播放器解析用
 * 另外 `FastStreamProxy.handleM3u8Request` 在判 master 之前会先
 * `while (isMaster) { 跟随最高档 variant }` 把 master **降级成叶子清单**，
 * 于是真正的叶子清单几乎不会带着 `STREAM-INF` 走到分流那一步。
 *
 * 本测试把「TV 判据只由 STREAM-INF 决定」钉死：
 * 谁日后往 TV 判据里加 `MEDIA`（或把手机端那段 or 条件抄过来），CI 直接红。
 */
class HlsMasterDetectTest {

    /** 真实叶子清单的最小形态：`#EXT-X-MEDIA-SEQUENCE` + 两片 + `#EXT-X-ENDLIST`。 */
    private val mediaWithSequence = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:4
        #EXT-X-MEDIA-SEQUENCE:0
        #EXTINF:4.000,
        plist0.ts
        #EXTINF:4.000,
        plist1.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test
    fun media_playlist_with_media_sequence_is_not_master() {
        assertFalse(
            "MEDIA-SEQUENCE 是 media playlist 的固有字段，绝不能当成 master 标志",
            HlsBestVariant.isMaster(mediaWithSequence),
        )
        assertFalse(MasterPlaylist.isMaster(mediaWithSequence))
    }

    @Test
    fun media_playlist_with_audio_media_tag_is_not_master() {
        // `#EXT-X-MEDIA:` 是音轨声明，不含 STREAM-INF 时同样不是 master。
        val withAudio = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="中文",URI="audio.m3u8"
            #EXTINF:4.000,
            p0.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        assertFalse(HlsBestVariant.isMaster(withAudio))
        assertFalse(MasterPlaylist.isMaster(withAudio))
    }

    @Test
    fun real_master_is_still_master() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            v1/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720
            v2/index.m3u8
        """.trimIndent()
        assertTrue(HlsBestVariant.isMaster(master))
        assertTrue(MasterPlaylist.isMaster(master))
    }

    @Test
    fun media_playlist_is_media() {
        // MasterPlaylist 的 isMedia 是 isMaster 的正向补充：
        // 「含 EXTINF 或 TARGETDURATION 且不是 master」才是可播的叶子清单。
        assertTrue(MasterPlaylist.isMedia(mediaWithSequence))
    }

    @Test
    fun only_media_tag_without_stream_inf_is_not_master() {
        // 对照组：手机端 v2.9.8 的判据在这一份文本上会返回 true（因为它 contains MEDIA），
        // TV 端必须返回 false。两端的差异就在这里。
        val onlyMediaTag = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,URI=\"a.m3u8\"\n" +
            "#EXTINF:4,\n" +
            "x.ts"
        assertFalse(HlsBestVariant.isMaster(onlyMediaTag))
        assertFalse(MasterPlaylist.isMaster(onlyMediaTag))
    }
}
