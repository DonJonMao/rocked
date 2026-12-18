package com.inspection.demo.glass

import com.inspection.demo.protocol.ManualAssetCode

/** Two levels for alphabetic input; GB2312 level one is sorted by phonetic initial. */
internal class TempleEditor(
    private val screen: TempleScreen,
    private val label: String,
    private val kind: String,
    initial: String,
    private val changed: (String, () -> Unit) -> Unit,
    private val done: () -> Unit,
) {
    private var text = initial
    private val digits = "0123456789"
    private val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val punctuation = ManualAssetCode.symbols
    private val phrases = listOf("超出标准", "现场已复核", "设备停机", "备用设备", "不涉及", "自动", "手动", "送风", "制冷", "自定义模式")

    fun open(focus: Int = 0) {
        val items = mutableListOf(Action("确认输入", done))
        fun addChars(chars: String) {
            chars.forEach { c ->
                val index = items.size
                items += Action(c.toString()) { change(text + c, index) }
            }
        }
        fun addGroup(title: String, group: String) {
            val index = items.size
            items += Action(title) { pick(group.map { it.toString() }, index) }
        }
        // Put uppercase groups and direct number keys on opposite sides of the starting focus.
        // Never derive offered characters or focus from the assigned asset.
        if (kind == "code") alphabet.chunked(6).forEach { addGroup("大写 $it", it) }
        val backspace = items.size
        items += Action("退格") { change(text.dropLast(1), backspace) }
        if (kind != "code") addChars(when (kind) {
            "time" -> "$digits:"
            "number" -> "$digits.-+eE"
            else -> "$digits-"
        })
        if (kind == "number") {
            val space = items.size
            items += Action("空格") { change(text + " ", space) }
        }
        if (kind == "text" || kind == "code") {
            addGroup("ABC 字母", alphabet)
            addGroup("abc 字母", alphabet.lowercase())
            addGroup("符号 / 空格", punctuation)
        }
        if (kind == "text") {
            val index = items.size
            items += Action("常用短语") { pick(phrases, index) }
        }
        if (kind == "code" || kind == "text") {
            val index = items.size
            items += Action("中文 · 按拼音首字母") { chinese(index) }
        }
        items += Action("清空输入") { change("", 0) }
        // Keep the same indices for long codes when typing across the preview threshold.
        if (kind == "code" || text.length > 28) items += Action("查看全文") { readPages(screen, label, text) { open() } }
        if (kind == "code") addChars(digits.reversed() + "-")
        val hint = if (kind == "code") "\n从确认输入前滑选大写，后滑选 - 和数字" else ""
        screen.show("输入 · $label", "当前  ${text.takeLast(32).ifEmpty { "未填写" }}$hint", items, focus, onBack = done)
    }

    private fun pick(options: List<String>, index: Int, parent: () -> Unit = { open(index) }) {
        screen.show(label, "当前  ${text.takeLast(32)}", options.map { part ->
            Action(if (part == " ") "空格" else part) { change(text + part, index) }
        }, onBack = parent)
    }

    private fun change(value: String, index: Int) {
        if (value.length > ManualAssetCode.maximumLength) { screen.error("最多输入 256 个字符"); return }
        changed(value) {
            text = value
            open(index)
        }
    }

    private fun chinese(index: Int) {
        val initials = "ABCDEFGHJKLMNOPQRSTWXYZ"
        val starts = listOf(1601,1637,1833,2078,2274,2302,2433,2594,2787,3106,3212,3472,
            3635,3722,3730,3858,4027,4086,4390,4558,4684,4925,5249,5590)
        screen.show("选择拼音首字母", "常用汉字 · 按首字母分组", initials.mapIndexed { i, letter ->
            Action(letter.toString()) {
                val charset = charset("GB2312")
                val characters = (starts[i] until starts[i + 1]).filter { it % 100 in 1..94 }.map {
                    String(byteArrayOf((it / 100 + 160).toByte(), (it % 100 + 160).toByte()), charset)
                }
                fun pages() {
                    screen.show("拼音 $letter", "先选一组，再选汉字", characters.chunked(12).map { group ->
                        Action(group.joinToString("")) { pick(group, index) { pages() } }
                    }) { chinese(index) }
                }
                pages()
            }
        }) { open(index) }
    }
}

internal fun readPages(screen: TempleScreen, title: String, body: String, done: () -> Unit) {
    val pages = body.lines().flatMap { it.chunked(16) }.chunked(3).map { it.joinToString("\n") }.ifEmpty { listOf("无") }
    fun page(index: Int) {
        val choices = buildList {
            if (index < pages.lastIndex) add(Action("下一页") { page(index + 1) })
            add(Action("返回", done))
            if (index > 0) add(Action("上一页") { page(index - 1) })
        }
        screen.show("$title  ${index + 1}/${pages.size}", pages[index], choices, onBack = done)
    }
    page(0)
}
