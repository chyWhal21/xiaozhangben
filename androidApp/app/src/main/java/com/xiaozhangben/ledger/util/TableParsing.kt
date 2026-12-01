package com.xiaozhangben.ledger.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/** 导入文件本身无法解析时抛出；消息会直接显示给用户。 */
class ImportFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class TableRow(val rowNumber: Int, val cells: List<String>)

data class ParsedTable(
    val rows: List<TableRow>,
    val warnings: List<String>
)

/**
 * 纯 JVM 表格解析，不依赖 Android，便于在主机上直接验证。
 *
 * XLSX 只流式读取需要的 XML 条目，不把整个压缩包解压进内存，也不读取样式表。
 */
object TableParser {

    const val MAX_FILE_BYTES = 20L * 1024 * 1024
    const val MAX_ENTRY_BYTES = 50L * 1024 * 1024
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 100L * 1024 * 1024
    const val MAX_SHARED_STRINGS = 200_000
    const val MAX_DATA_ROWS = 50_000
    const val MAX_CELLS = 500_000

    private const val WORKBOOK = "xl/workbook.xml"
    private const val WORKBOOK_RELS = "xl/_rels/workbook.xml.rels"
    private const val SHARED_STRINGS = "xl/sharedStrings.xml"
    private const val MAX_COLUMNS = 16_384
    private const val MAX_TABLE_ROWS = MAX_DATA_ROWS + 200
    private const val MAX_TABLE_CELLS = MAX_CELLS + 5_000
    private const val REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    fun parse(bytes: ByteArray, fileName: String): ParsedTable {
        if (bytes.isEmpty()) throw ImportFormatException("文件是空的")
        if (bytes.size.toLong() > MAX_FILE_BYTES) {
            throw ImportFormatException("文件超过 20 MB，已取消导入")
        }
        val lowerName = fileName.lowercase(Locale.ROOT)
        if (lowerName.endsWith(".xls")) {
            throw ImportFormatException("不支持 .xls 旧格式，请另存为 .xlsx 或 CSV")
        }
        if (startsWithOle(bytes)) {
            throw ImportFormatException("不支持 .xls 旧格式，请另存为 .xlsx 或 CSV")
        }
        if (startsWithZip(bytes)) return parseXlsx(bytes)
        if (lowerName.endsWith(".xlsx")) {
            throw ImportFormatException("xlsx 文件已损坏或不是有效的压缩包，已取消导入")
        }
        return parseCsv(bytes)
    }

    private fun startsWithZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()

    private fun startsWithOle(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
            bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() &&
            bytes[2] == 0x11.toByte() && bytes[3] == 0xE0.toByte() &&
            bytes[4] == 0xA1.toByte() && bytes[5] == 0xB1.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0xE1.toByte()

    /* ---------- CSV ---------- */

    private fun parseCsv(bytes: ByteArray): ParsedTable {
        val text = decodeCsv(bytes).removePrefix("\uFEFF")
        if (text.isBlank()) throw ImportFormatException("文件是空的")
        val delimiter = detectDelimiter(text)
        val records = splitCsv(text, delimiter)
        if (records.isEmpty()) throw ImportFormatException("CSV 没有可读取的行")
        if (records.size > MAX_TABLE_ROWS) {
            throw ImportFormatException("数据行超过 50,000 行，已取消导入")
        }
        var cells = 0
        for (record in records) {
            cells += record.cells.size
            if (cells > MAX_TABLE_CELLS) {
                throw ImportFormatException("单元格超过 500,000 个，已取消导入")
            }
        }
        return ParsedTable(
            records.map { TableRow(it.line, it.cells) },
            emptyList()
        )
    }

    private fun decodeCsv(bytes: ByteArray): String {
        val offset = if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) 3 else 0
        val payload = if (offset == 0) bytes else bytes.copyOfRange(offset, bytes.size)
        val utf8 = strictDecode(payload, Charsets.UTF_8)
        if (utf8 != null) return utf8
        val gbk = strictDecode(payload, Charset.forName("GBK"))
            ?: throw ImportFormatException("CSV 编码无法识别：既不是 UTF-8，也不是 GBK")
        return gbk
    }

    private fun strictDecode(bytes: ByteArray, charset: Charset): String? = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun detectDelimiter(text: String): Char {
        var commas = 0
        var tabs = 0
        var inQuotes = false
        var lines = 0
        var i = 0
        while (i < text.length && lines < 20) {
            val c = text[i]
            when {
                c == '"' -> {
                    if (inQuotes && i + 1 < text.length && text[i + 1] == '"') {
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                c == ',' && !inQuotes -> commas++
                c == '\t' && !inQuotes -> tabs++
                c == '\n' && !inQuotes -> lines++
                c == '\r' && !inQuotes -> {
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                    lines++
                }
            }
            i++
        }
        if (commas == 0 && tabs == 0) {
            throw ImportFormatException("无法识别分隔符：CSV 需要逗号或制表符")
        }
        return if (tabs > commas) '\t' else ','
    }

    private data class CsvRecord(val line: Int, val cells: List<String>)

    private fun splitCsv(text: String, delimiter: Char): List<CsvRecord> {
        val records = mutableListOf<CsvRecord>()
        var cells = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var quoteClosed = false
        var line = 1
        var recordLine = 1
        var totalCells = 0
        var i = 0

        fun finishField() {
            cells.add(field.toString())
            field.setLength(0)
            quoteClosed = false
        }

        fun finishRecord() {
            finishField()
            if (records.size >= MAX_TABLE_ROWS) {
                throw ImportFormatException("数据行超过 50,000 行，已取消导入")
            }
            totalCells += cells.size
            if (totalCells > MAX_TABLE_CELLS) {
                throw ImportFormatException("单元格超过 500,000 个，已取消导入")
            }
            records.add(CsvRecord(recordLine, cells.toList()))
            cells = mutableListOf()
            recordLine = line
        }

        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                when {
                    c == '"' && i + 1 < text.length && text[i + 1] == '"' -> {
                        field.append('"')
                        i += 2
                        continue
                    }
                    c == '"' -> {
                        inQuotes = false
                        quoteClosed = true
                    }
                    c == '\r' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                        field.append('\n')
                        line++
                    }
                    else -> {
                        field.append(c)
                        if (c == '\n') line++
                    }
                }
                i++
                continue
            }

            if (quoteClosed && c != delimiter && c != '\r' && c != '\n' && c != ' ' && c != '\t') {
                throw ImportFormatException("CSV 第 $line 行引号后存在非法字符")
            }

            when {
                c == '"' -> {
                    if (field.isEmpty()) {
                        inQuotes = true
                    } else {
                        throw ImportFormatException("CSV 第 $line 行引号位置不合法")
                    }
                }
                c == delimiter -> finishField()
                c == '\r' || c == '\n' -> {
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    line++
                    finishRecord()
                }
                else -> field.append(c)
            }
            i++
        }
        if (inQuotes) throw ImportFormatException("CSV 引号未闭合，无法安全解析")
        if (field.isNotEmpty() || cells.isNotEmpty()) {
            finishRecord()
        }
        return records
    }

    /* ---------- XLSX ---------- */

    private fun parseXlsx(bytes: ByteArray): ParsedTable {
        try {
            val firstPass = scanWorkbook(bytes)
            val workbook = parseWorkbook(firstPass.workbook)
            if (workbook.sheetCount <= 0 || workbook.firstSheetName.isBlank()) {
                throw ImportFormatException("xlsx 中没有工作表")
            }
            val target = resolveSheetPath(firstPass.rels, workbook.firstSheetRid)
            val secondPass = readSheetEntries(bytes, target)
            val shared = secondPass.sharedStrings?.let(::parseSharedStrings) ?: emptyList()
            val sheet = parseSheet(secondPass.sheet, shared)

            val warnings = mutableListOf<String>()
            if (workbook.sheetCount > 1) warnings += "仅读取了第一个工作表"
            if (sheet.mergedCells > 0) warnings += "检测到合并单元格，数据可能不完整"
            if (sheet.rows.isEmpty()) throw ImportFormatException("第一个工作表没有数据")
            return ParsedTable(sheet.rows, warnings)
        } catch (e: ImportFormatException) {
            throw e
        } catch (e: ZipException) {
            throw ImportFormatException("xlsx 压缩包已损坏，已取消导入", e)
        } catch (e: Exception) {
            throw ImportFormatException("xlsx 解析失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private data class WorkbookScan(val workbook: ByteArray, val rels: ByteArray)

    private fun scanWorkbook(bytes: ByteArray): WorkbookScan {
        var workbook: ByteArray? = null
        var rels: ByteArray? = null
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = safeEntryName(entry.name)
                if (entry.size > MAX_ENTRY_BYTES) {
                    throw ImportFormatException("xlsx 单条目解压后超过 50 MB，已取消导入")
                }
                val capture = name.equals(WORKBOOK, true) || name.equals(WORKBOOK_RELS, true)
                val out = if (capture) ByteArrayOutputStream() else null
                val count = readZipEntry(zip, out, name)
                total += count
                if (total > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                    throw ImportFormatException("xlsx 解压总量超过 100 MB，已取消导入")
                }
                if (name.equals(WORKBOOK, true)) {
                    if (workbook != null) throw ImportFormatException("xlsx 含有重复的 workbook.xml")
                    workbook = out?.toByteArray()
                } else if (name.equals(WORKBOOK_RELS, true)) {
                    if (rels != null) throw ImportFormatException("xlsx 含有重复的 workbook.xml.rels")
                    rels = out?.toByteArray()
                }
            }
        }
        return WorkbookScan(
            workbook ?: throw ImportFormatException("xlsx 缺少 xl/workbook.xml"),
            rels ?: throw ImportFormatException("xlsx 缺少工作簿关系文件")
        )
    }

    private data class SheetEntries(val sheet: ByteArray, val sharedStrings: ByteArray?)

    private fun readSheetEntries(bytes: ByteArray, target: String): SheetEntries {
        var sheet: ByteArray? = null
        var shared: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = safeEntryName(entry.name)
                val wanted = name.equals(target, true) || name.equals(SHARED_STRINGS, true)
                if (!wanted) continue
                if (entry.size > MAX_ENTRY_BYTES) {
                    throw ImportFormatException("xlsx 单条目解压后超过 50 MB，已取消导入")
                }
                val out = ByteArrayOutputStream()
                readZipEntry(zip, out, name)
                if (name.equals(target, true)) {
                    if (sheet != null) throw ImportFormatException("xlsx 目标工作表条目重复")
                    sheet = out.toByteArray()
                } else {
                    if (shared != null) throw ImportFormatException("xlsx 共享字符串条目重复")
                    shared = out.toByteArray()
                }
            }
        }
        return SheetEntries(
            sheet ?: throw ImportFormatException("xlsx 找不到第一个工作表的数据文件"),
            shared
        )
    }

    private fun readZipEntry(zip: ZipInputStream, out: ByteArrayOutputStream?, name: String): Long {
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = zip.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_ENTRY_BYTES) {
                throw ImportFormatException("xlsx 条目「$name」解压后超过 50 MB，已取消导入")
            }
            out?.write(buffer, 0, n)
        }
        return total
    }

    private fun safeEntryName(raw: String): String {
        val name = raw.replace('\\', '/')
        if (name.startsWith("/") || name.split('/').any { it == ".." }) {
            throw ImportFormatException("xlsx 含有不安全的条目路径")
        }
        return name
    }

    private data class WorkbookInfo(
        val firstSheetName: String,
        val firstSheetRid: String,
        val sheetCount: Int
    )

    private fun parseWorkbook(bytes: ByteArray): WorkbookInfo {
        val handler = object : DefaultHandler() {
            var count = 0
            var firstName = ""
            var firstRid = ""

            override fun startElement(uri: String?, localName: String?, qName: String?, attrs: Attributes) {
                val name = xmlName(localName, qName)
                if (name != "sheet") return
                count++
                if (count != 1) return
                firstName = attrs.getValue("name").orEmpty()
                firstRid = attrs.getValue(REL_NS, "id")
                    ?: attrs.getValue("r:id")
                    ?: run {
                        var found = ""
                        for (i in 0 until attrs.length) {
                            if (attrs.getLocalName(i) == "id" || attrs.getQName(i) == "r:id") {
                                found = attrs.getValue(i)
                                break
                            }
                        }
                        found
                    }
            }
        }
        parseSax(bytes, handler, "workbook.xml")
        if (handler.firstRid.isBlank()) throw ImportFormatException("xlsx 第一个工作表缺少关系 ID")
        return WorkbookInfo(handler.firstName, handler.firstRid, handler.count)
    }

    private fun parseRelationships(bytes: ByteArray): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attrs: Attributes) {
                if (xmlName(localName, qName) != "Relationship") return
                val id = attrs.getValue("Id") ?: return
                val target = attrs.getValue("Target") ?: return
                if (attrs.getValue("TargetMode").equals("External", true)) return
                map[id] = target
            }
        }
        parseSax(bytes, handler, "workbook.xml.rels")
        return map
    }

    private fun resolveSheetPath(relsBytes: ByteArray, rid: String): String {
        val rels = parseRelationships(relsBytes)
        val raw = rels[rid] ?: throw ImportFormatException("xlsx 工作表关系无法解析")
        val candidate = if (raw.startsWith("/")) raw.drop(1) else {
            if (raw.startsWith("xl/")) raw else "xl/$raw"
        }
        val parts = mutableListOf<String>()
        for (part in candidate.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) throw ImportFormatException("xlsx 工作表路径越界")
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts += part
            }
        }
        val path = parts.joinToString("/")
        if (path.isBlank()) throw ImportFormatException("xlsx 工作表路径为空")
        return path
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val values = mutableListOf<String>()
        val handler = object : DefaultHandler() {
            var inSi = false
            var inText = false
            var phoneticDepth = 0
            val current = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String?, attrs: Attributes) {
                when (xmlName(localName, qName)) {
                    "si" -> {
                        inSi = true
                        current.setLength(0)
                    }
                    "rPh" -> if (inSi) phoneticDepth++
                    "t" -> if (inSi && phoneticDepth == 0) inText = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inSi && inText) current.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                when (xmlName(localName, qName)) {
                    "t" -> inText = false
                    "rPh" -> if (phoneticDepth > 0) phoneticDepth--
                    "si" -> {
                        values += current.toString()
                        if (values.size > MAX_SHARED_STRINGS) {
                            throw ImportFormatException("xlsx 共享字符串超过 200,000 条，已取消导入")
                        }
                        inSi = false
                        inText = false
                    }
                }
            }
        }
        parseSax(bytes, handler, "sharedStrings.xml")
        return values
    }

    private data class SheetData(val rows: List<TableRow>, val mergedCells: Int)

    private fun parseSheet(bytes: ByteArray, sharedStrings: List<String>): SheetData {
        val handler = object : DefaultHandler() {
            val rows = mutableListOf<TableRow>()
            var mergedCells = 0
            private var cells = mutableListOf<String>()
            private var rowNumber = 0
            private var lastRowNumber = 0
            private var nextColumn = 0
            private var currentColumn = -1
            private var cellType = ""
            private var rowHasContent = false
            private var cellCount = 0
            private val value = StringBuilder()
            private val inline = StringBuilder()
            private var inValue = false
            private var inInline = false
            private var inInlineText = false
            private var inlinePhonetic = 0

            override fun startElement(uri: String?, localName: String?, qName: String?, attrs: Attributes) {
                when (xmlName(localName, qName)) {
                    "row" -> {
                        val rawRow = attrs.getValue("r")?.toIntOrNull()
                        rowNumber = when {
                            rawRow == null -> lastRowNumber + 1
                            rawRow > 0 -> rawRow
                            else -> throw ImportFormatException("xlsx 行号无效")
                        }
                        lastRowNumber = rowNumber
                        cells = mutableListOf()
                        nextColumn = 0
                        rowHasContent = false
                    }
                    "c" -> {
                        val ref = attrs.getValue("r").orEmpty()
                        currentColumn = if (ref.isNotEmpty()) columnIndex(ref) else nextColumn
                        if (currentColumn !in 0 until MAX_COLUMNS) {
                            throw ImportFormatException("xlsx 单元格列超出范围：$ref")
                        }
                        nextColumn = currentColumn + 1
                        cellType = attrs.getValue("t").orEmpty()
                        value.setLength(0)
                        inline.setLength(0)
                        inValue = false
                        inInline = false
                        inInlineText = false
                        inlinePhonetic = 0
                    }
                    "v" -> if (currentColumn >= 0) inValue = true
                    "is" -> if (currentColumn >= 0) inInline = true
                    "rPh" -> if (inInline) inlinePhonetic++
                    "t" -> if (inInline && inlinePhonetic == 0) inInlineText = true
                    "mergeCell" -> mergedCells++
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inValue) value.append(ch, start, length)
                if (inInlineText) inline.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                when (xmlName(localName, qName)) {
                    "v" -> inValue = false
                    "t" -> inInlineText = false
                    "rPh" -> if (inlinePhonetic > 0) inlinePhonetic--
                    "is" -> inInline = false
                    "c" -> {
                        if (currentColumn >= 0) {
                            val text = cellText(cellType, value.toString(), inline.toString(), sharedStrings)
                            if (cells.size < currentColumn) {
                                repeat(currentColumn - cells.size) { cells += "" }
                            }
                            if (cells.size == currentColumn) cells += text else cells[currentColumn] = text
                            if (text.isNotEmpty()) rowHasContent = true
                        }
                        currentColumn = -1
                        value.setLength(0)
                        inline.setLength(0)
                    }
                    "row" -> if (rowHasContent) commitRow()
                }
            }

            private fun commitRow() {
                var end = cells.size
                while (end > 0 && cells[end - 1].isEmpty()) end--
                if (end == 0) return
                val normalized = cells.subList(0, end).toList()
                cellCount += normalized.size
                if (cellCount > MAX_CELLS) {
                    throw ImportFormatException("xlsx 单元格超过 500,000 个，已取消导入")
                }
                if (rows.size >= MAX_TABLE_ROWS) {
                    throw ImportFormatException("数据行超过 50,000 行，已取消导入")
                }
                rows += TableRow(rowNumber, normalized)
            }
        }
        parseSax(bytes, handler, "worksheet")
        return SheetData(handler.rows, handler.mergedCells)
    }

    private fun cellText(type: String, rawValue: String, inline: String, shared: List<String>): String =
        when (type) {
            "s" -> {
                val idx = rawValue.trim().toIntOrNull()
                    ?: throw ImportFormatException("xlsx 共享字符串索引无效：${rawValue.trim()}")
                shared.getOrNull(idx)
                    ?: throw ImportFormatException("xlsx 共享字符串索引越界：$idx")
            }
            "inlineStr" -> inline
            "b" -> when (rawValue.trim().lowercase(Locale.ROOT)) {
                "1", "true" -> "TRUE"
                "0", "false" -> "FALSE"
                else -> ""
            }
            "e" -> ""
            else -> rawValue
        }

    private fun columnIndex(ref: String): Int {
        var result = 0
        var letters = 0
        for (c in ref) {
            if (!c.isLetter()) break
            val upper = c.uppercaseChar()
            if (upper !in 'A'..'Z') break
            result = result * 26 + (upper - 'A' + 1)
            letters++
            if (letters > 3) throw ImportFormatException("xlsx 单元格引用无效：$ref")
        }
        if (letters == 0) throw ImportFormatException("xlsx 单元格引用无效：$ref")
        return result - 1
    }

    private fun parseSax(bytes: ByteArray, handler: DefaultHandler, label: String) {
        rejectDoctype(bytes, label)
        try {
            val factory = SAXParserFactory.newInstance()
            factory.isNamespaceAware = true
            factory.isValidating = false
            try {
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            } catch (_: Exception) {
                // 不同 Android 版本的 SAX 实现支持项不同；仍然用空实体解析器阻断外部实体。
            }
            val parser = factory.newSAXParser()
            parser.xmlReader.entityResolver = org.xml.sax.EntityResolver { _, _ ->
                InputSource(StringReader(""))
            }
            parser.parse(ByteArrayInputStream(bytes), handler)
        } catch (e: ImportFormatException) {
            throw e
        } catch (e: Exception) {
            throw ImportFormatException("xlsx 的 $label 已损坏，无法安全解析", e)
        }
    }

    private fun xmlName(localName: String?, qName: String?): String {
        if (!localName.isNullOrEmpty()) return localName
        val q = qName.orEmpty()
        return q.substringAfter(':')
    }

    /** 阻断 DTD 与实体展开，避免导入文件利用 XXE 或实体膨胀。 */
    private fun rejectDoctype(bytes: ByteArray, label: String) {
        val needle = "<!DOCTYPE".toByteArray(Charsets.US_ASCII)
        if (bytes.size < needle.size) return
        outer@ for (i in 0..bytes.size - needle.size) {
            for (j in needle.indices) {
                val actual = bytes[i + j].toInt() and 0xff
                val expected = needle[j].toInt() and 0xff
                val folded = if (actual in 'a'.code..'z'.code) actual - 32 else actual
                if (folded != expected) continue@outer
            }
            throw ImportFormatException("xlsx 的 $label 含有不允许的 DOCTYPE")
        }
    }
}
