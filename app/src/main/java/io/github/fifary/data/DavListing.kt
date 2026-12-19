package io.github.fifary.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

internal data class DavEntry(
    val url: String,
    val relative: String,
    val directory: Boolean,
    val modified: String?,
    val size: Long,
)

private fun Element.children(name: String): List<Element> =
    (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
        .filter { it.localName == name && it.namespaceURI == "DAV:" }

// WebDAV 的 href 是 URL 路径，不是表单。按段解码能区分空格和字面量加号。
internal fun parseDavListing(base: String, directory: String, xml: String): List<DavEntry> {
    val root = base.toHttpUrl()
    val dir = directory.toHttpUrl()
    val prefix = root.pathSegments.dropLastWhile { it.isEmpty() }
    val parent = dir.pathSegments.dropLastWhile { it.isEmpty() }
    check(!xml.contains("<!DOCTYPE", ignoreCase = true)) { "无法读取 WebDAV 目录" }
    val document = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    val result = document.documentElement
    check(result.localName == "multistatus" && result.namespaceURI == "DAV:") { "不是 WebDAV 目录" }
    var listedSelf = false
    val entries = mutableListOf<DavEntry>()
    for (response in result.children("response")) {
        val href = checkNotNull(response.children("href").singleOrNull()?.textContent?.trim())
        val url = checkNotNull(dir.resolve(href)) { "无法解析 WebDAV 地址" }
        check(url.scheme == root.scheme && url.host == root.host && url.port == root.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
        ) { "WebDAV 返回了其他服务的地址" }
        val segments = url.pathSegments.dropLastWhile { it.isEmpty() }
        check(segments.take(prefix.size) == prefix && segments.all {
            it.isNotEmpty() && it != "." && it != ".." && '/' !in it && '\\' !in it && '\u0000' !in it
        }) { "WebDAV 返回了无效路径" }

        val props = response.children("propstat").filter {
            val status = it.children("status").singleOrNull()?.textContent.orEmpty()
            Regex("""\s2\d\d\b""").containsMatchIn(status)
        }.flatMap { it.children("prop") }
        fun property(name: String) = props.firstNotNullOfOrNull { it.children(name).firstOrNull() }
        val type = checkNotNull(property("resourcetype")) { "WebDAV 未返回文件类型" }
        val folder = type.children("collection").isNotEmpty()
        if (segments == parent && folder) {
            listedSelf = true
            continue
        }
        check(segments.dropLast(1) == parent) { "WebDAV 返回了其他目录的内容" }
        entries += DavEntry(
            url.toString(), segments.drop(prefix.size).joinToString("/"), folder,
            property("getlastmodified")?.textContent?.trim(),
            property("getcontentlength")?.textContent?.trim()?.toLongOrNull() ?: 0L,
        )
    }
    check(listedSelf) { "WebDAV 目录不完整，已停止同步" }
    return entries
}
