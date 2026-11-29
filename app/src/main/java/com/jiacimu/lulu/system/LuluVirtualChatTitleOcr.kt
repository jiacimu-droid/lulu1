package com.jiacimu.lulu.system

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Read an actual rendered chat title when Android accessibility omits that
 * TextView. This is a narrowly scoped, offline, read-only supplement to the
 * existing semantic node path, NOT an alternative authority to click/send.
 *
 * Only screenshot pixels belonging to the role's already verified independent
 * app display are processed. Nothing is persisted or sent to an OCR server.
 */
internal object LuluVirtualChatTitleOcr {
    data class Line(val text: String, val bounds: LuluVirtualChatSendPolicy.ComposerBounds)

    /** Never treat OCR text from a conversation bubble, search result or system
     * status bar as a verified chat title. Header location + exact text required.
     * The composer, app window and the send control are checked independently. */
    fun hasExactToolbarTitle(
        lines: List<Line>, recipient: String, width: Int, height: Int,
        centeredToolbar: Boolean = false,
    ): Boolean {
        if (width <= 0 || height <= 0 ||
            !LuluVirtualChatSendPolicy.validRecipient(recipient)) return false
        val candidates = lines.filter { line ->
            val b = line.bounds
            val usualToolbar = b.centerY >= height * 3 / 100
            val edgeToEdgeTitle = centeredToolbar &&
                b.centerX in (width * 35 / 100)..(width * 65 / 100) && b.top >= 0
            b.width > 0 && b.height > 0 &&
                b.left >= width / 10 && b.centerX <= width * 92 / 100 &&
                b.centerY <= height * 14 / 100 && (usualToolbar || edgeToEdgeTitle) &&
                b.bottom < height * 18 / 100 &&
                LuluVirtualChatSendPolicy.headerMatches(line.text, null, recipient)
        }.map { it.bounds }
        return LuluVirtualChatSendPolicy.uniqueHeaderTitle(candidates, height)
    }

    private suspend fun readLines(image: Bitmap): List<Line> =
        readLinesOrNull(image).orEmpty()

    private suspend fun readLinesOrNull(image: Bitmap): List<Line>? =
        suspendCancellableCoroutine { continuation ->
            val recognizer = TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build())
            // Close and recycle in the task callback, not on coroutine timeout:
            // the recognizer may still be reading these pixels.
            try {
                recognizer.process(InputImage.fromBitmap(image, 0))
                    .addOnSuccessListener { result ->
                        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                            line.boundingBox?.let { bounds ->
                                Line(line.text,
                                    LuluVirtualChatSendPolicy.ComposerBounds(
                                        bounds.left, bounds.top, bounds.right, bounds.bottom))
                            }
                        }
                        if (continuation.isActive) continuation.resume(lines)
                    }
                    .addOnFailureListener {
                        if (continuation.isActive) continuation.resume(null)
                    }
                    .addOnCompleteListener {
                        recognizer.close()
                        image.recycle()
                    }
            } catch (_: Exception) {
                recognizer.close()
                image.recycle()
                if (continuation.isActive) continuation.resume(null)
            }
        }

    /** Keep clipped names from becoming a falsely exact hit after cropping
     * away the back badge and the overflow button on WeChat's title row. */
    fun interiorToolbarLines(lines: List<Line>, left: Int, right: Int): List<Line> =
        lines.filter { it.bounds.left > 2 && it.bounds.right < right - left - 2 }
            .map { line -> line.copy(bounds = line.bounds.copy(
                left = line.bounds.left + left, right = line.bounds.right + left)) }

    private suspend fun screenshotHasTitle(
        screenshot: Bitmap, packageName: String, recipient: String,
    ): Boolean {
        val width = screenshot.width
        val height = screenshot.height
        val top = height * 18 / 100
        if (width <= 0 || top <= 0) return false
        val wechat = packageName == LuluVirtualChatSendPolicy.WECHAT
        val complete = readLines(Bitmap.createBitmap(screenshot, 0, 0, width, top))
        if (hasExactToolbarTitle(complete, recipient, width, height, centeredToolbar = wechat))
            return true
        if (!wechat) return false
        val left = width / 5
        val right = width - left
        val centered = readLines(Bitmap.createBitmap(screenshot, left, 0, right - left, top))
        return hasExactToolbarTitle(interiorToolbarLines(centered, left, right),
            recipient, width, height, centeredToolbar = true)
    }

    private suspend fun decodeVerifiedFrame(frame: String): Bitmap? = withContext(Dispatchers.IO) {
        val bytes = java.util.Base64.getDecoder().decode(frame.removePrefix("data:image/jpeg;base64,"))
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    data class SharePreview(val pickerVisible: Boolean, val recipient: Pair<Int, Int>?,
        val confirmationVisible: Boolean)

    suspend fun inspectSharePreview(frame: String): SharePreview? = withTimeoutOrNull(5_000L) {
        screenshotGate.withLock {
            val image = decodeVerifiedFrame(frame) ?: return@withLock null
            val width = image.width
            val height = image.height
            val lines = readLinesOrNull(image) ?: return@withLock null
            classifySharePreview(lines, width, height)
        }
    }

    internal fun classifySharePreview(lines: List<Line>, width: Int, height: Int): SharePreview {
        val title = lines.any { it.bounds.centerY in 0..(height * 16 / 100) &&
            it.text.trim() in setOf("选择聊天", "选择联系人", "选择朋友", "发送给朋友") }
        val recipients = lines.filter {
            it.text.trim() == "文件传输助手" &&
                it.bounds.centerY in (height * 16 / 100)..(height * 87 / 100) &&
                it.bounds.centerX in (width / 10)..(width * 85 / 100)
        }
        val testBody = lines.singleOrNull {
            it.text.trim() == com.wangzan101.mika.cap.phone.shell.LuluShellDisplayMain.WECHAT_SHARE_TEST_TEXT
        }
        val confirmed = testBody != null &&
            recipients.any { it.bounds.centerY < testBody.bounds.centerY &&
                testBody.bounds.centerY - it.bounds.centerY < height / 4 } &&
            lines.any { it.text.trim() == "发送" && it.bounds.centerY > testBody.bounds.centerY } &&
            lines.any { it.text.trim() == "取消" && it.bounds.centerY > testBody.bounds.centerY }
        val hasConversationList = lines.any {
            it.text.trim() in setOf("最近聊天", "最近联系人", "多选", "创建新的聊天", "搜索")
        }
        val point = recipients.singleOrNull()?.bounds?.takeIf {
            title && hasConversationList && testBody == null
        }?.let { it.centerX * 1000 / width to it.centerY * 1000 / height }
        return SharePreview(title, point, confirmed)
    }

    suspend fun findTextComposer(
        frame: String, recipient: String, imeTop: Int? = null,
    ): LuluVisualChatDraftPolicy.ComposerPoint? = withTimeoutOrNull(5_000L) {
        screenshotGate.withLock {
            val image = decodeVerifiedFrame(frame) ?: return@withLock null
            val width = image.width
            val height = image.height
            val lines = readLines(image)
            if (!hasExactToolbarTitle(lines, recipient, width, height, centeredToolbar = true))
                return@withLock null
            LuluVisualChatDraftPolicy.bottomTextComposer(lines, width, height, imeTop)
        }
    }

    /** Both images come from the session's already checked display. The
     * second image must be a real post-tap frame, supplied by the caller. */
    suspend fun checkTextComposerAfterTap(
        beforeFrame: String, x: Int, y: Int, recipient: String?,
        imeBefore: Int? = null, imeAfter: Int? = null,
        postTapFrame: suspend () -> Bitmap?,
    ): ComposerCheck = withTimeoutOrNull(8_000L) {
        screenshotGate.withLock {
            if (!LuluVisualChatDraftPolicy.composerPointSafe(x, y) ||
                !LuluVisualChatDraftPolicy.nearComposerRow(y, imeBefore))
                return@withLock ComposerCheck("point_outside_composer_region")
            suspend fun hint(image: Bitmap, afterTap: Boolean): ComposerCheck {
                val width = image.width
                val height = image.height
                val frame = if (afterTap) "after_tap" else "before_tap"
                val lines = readLinesOrNull(image) ?: return ComposerCheck("${frame}_ocr_failed")
                if (recipient != null && !hasExactToolbarTitle(
                        lines, recipient, width, height, centeredToolbar = true))
                    return ComposerCheck("${frame}_recipient_unverified")
                val row = LuluVisualChatDraftPolicy.textComposerHintY(
                    lines, width, height, x, y, afterTap, allowUnmovedAfterTap = recipient != null,
                    imeBefore = imeBefore, imeAfter = imeAfter)
                return if (row != null) ComposerCheck("composer_verified", row)
                    else ComposerCheck("${frame}_composer_unverified")
            }
            val after = postTapFrame() ?: return@withLock ComposerCheck("no_verified_post_tap_frame")
            val afterWidth = after.width
            val afterHeight = after.height
            val afterCheck = hint(after, afterTap = true)
            if (afterCheck.row == null) return@withLock afterCheck
            val before = decodeVerifiedFrame(beforeFrame)
                ?: return@withLock ComposerCheck("no_verified_pre_tap_frame")
            val beforeRatio = before.width.toLong() * afterHeight
            val afterRatio = afterWidth.toLong() * before.height
            if (kotlin.math.abs(beforeRatio - afterRatio) > beforeRatio / 50) {
                before.recycle()
                return@withLock ComposerCheck("frame_aspect_ratio_changed")
            }
            val beforeCheck = hint(before, afterTap = false)
            if (beforeCheck.row == null) beforeCheck else afterCheck
        }
    } ?: ComposerCheck("composer_check_timed_out")

    data class ComposerCheck(val reason: String, val row: Int? = null)

    /** The toolbar search field has its own evidence. A chat title, result
     * row or keyboard's search key cannot establish this same-screen pair. */
    fun weChatSearchRow(lines: List<Line>, width: Int, height: Int, x: Int, y: Int,
        expected: String? = null,
    ): Int? {
        if (width <= 0 || height <= 0 || !LuluVirtualTextInputPolicy.weChatSearchPoint(x, y)) return null
        val row = lines.singleOrNull { (text, box) ->
            text.trim() in setOf("取消", "Cancel") && box.left >= width * 75 / 100 &&
                box.right <= width && box.height in 1..height / 16 &&
                kotlin.math.abs(box.centerY * 1000L / height - y) <= 24
        }?.bounds ?: return null
        val field = lines.filter { (_, box) ->
            box.left >= width * 8 / 100 && box.right < row.left && box.height in 1..height / 16 &&
                kotlin.math.abs(box.centerY - row.centerY) <= height * 14 / 1000
        }.singleOrNull() ?: return null
        return (row.centerY * 1000L / height).toInt().takeIf {
            if (expected == null) field.text.trim() in setOf("搜索", "搜索微信", "Search", "Search WeChat")
            else field.text == expected
        }
    }

    suspend fun readWeChatSearchRow(x: Int, y: Int, expected: String? = null,
        frameSource: suspend () -> Bitmap?,
    ): Int? = withTimeoutOrNull(5_000L) {
        screenshotGate.withLock {
            val image = frameSource() ?: return@withLock null
            val width = image.width
            val height = image.height
            val toolbar = try {
                Bitmap.createBitmap(image, 0, 0, width, (height / 5).coerceAtLeast(1))
            } finally { if (height > 1) image.recycle() }
            val lines = readLinesOrNull(toolbar) ?: return@withLock null
            weChatSearchRow(lines, width, height, x, y, expected)
        }
    }

    /**
     * Strict visual route when a WeChat virtual window renders pixels but no
     * accessibility editor. A full screenshot is mandatory: never synthesize
     * a Send coordinate or infer typed text from a shell key dispatch.
     */
    suspend fun inspectVisualDraft(
        displayId: Int, packageName: String, recipient: String, message: String,
        composerY: Int,
        frameSource: suspend () -> Bitmap?,
        observedComposerY: Int? = null,
    ): LuluVisualChatDraftPolicy.Proof? = withTimeoutOrNull(8_000L) {
        screenshotGate.withLock {
            if (packageName != LuluVirtualChatSendPolicy.WECHAT) return@withLock null
            val before = withContext(Dispatchers.Main) {
                LuluAccessibilityService.virtualChatWindowIdentity(displayId, packageName)
            }
            if (before.isBlank()) return@withLock null
            // When present, the IME bounds exclude keyboard action labels.
            // Otherwise proof must use the established visual composer row.
            val imeTop = withContext(Dispatchers.Main) {
                LuluAccessibilityService.virtualChatImeTopPermille(displayId, packageName)
            }
            val image = frameSource() ?: return@withLock null
            val width = image.width
            val height = image.height
            val lines = readLines(image) // ownership recycled on ML Kit completion
            val after = withContext(Dispatchers.Main) {
                LuluAccessibilityService.virtualChatWindowIdentity(displayId, packageName)
            }
            val imeAfter = withContext(Dispatchers.Main) {
                LuluAccessibilityService.virtualChatImeTopPermille(displayId, packageName)
            }
            if (before != after || (imeTop == null) != (imeAfter == null) ||
                (imeTop != null && imeAfter != null && kotlin.math.abs(imeAfter - imeTop) > 30))
                return@withLock null
            val boundary = if (imeTop != null && imeAfter != null)
                height * minOf(imeTop, imeAfter) / 1000 else null
            LuluVisualChatDraftPolicy.verifiedDraft(
                lines, recipient, message, width, height, boundary, composerY, observedComposerY)
        }
    }

    /** Read-only, fresh-image client-bubble proof. One click remains one
     * click even if OCR fails: an ambiguous result must NOT trigger retries. */
    suspend fun outgoingAppearedVisually(
        displayId: Int, packageName: String, recipient: String, message: String,
        previousOutgoing: Int, composerY: Int, frameSource: suspend () -> Bitmap?,
    ): Boolean = withTimeoutOrNull(8_000L) {
        screenshotGate.withLock {
            if (packageName != LuluVirtualChatSendPolicy.WECHAT || previousOutgoing < 0 ||
                composerY !in 460..990)
                return@withLock false
            val before = withContext(Dispatchers.Main) {
                LuluAccessibilityService.virtualChatWindowIdentity(displayId, packageName)
            }
            if (before.isBlank()) return@withLock false
            val image = frameSource() ?: return@withLock false
            val width = image.width
            val height = image.height
            val lines = readLines(image)
            val after = withContext(Dispatchers.Main) {
                LuluAccessibilityService.virtualChatWindowIdentity(displayId, packageName)
            }
            before == after && after.isNotBlank() &&
                hasExactToolbarTitle(lines, recipient, width, height, centeredToolbar = true) &&
                LuluVisualChatDraftPolicy.outgoingCount(lines, message, width, height, composerY) > previousOutgoing
        }
    } ?: false

    private data class Proof(
        val displayId: Int, val packageName: String, val recipient: String,
        val fingerprint: String, val capturedAtMs: Long,
    )
    private val screenshotGate = Mutex()
    private var latestProof: Proof? = null
    private var lastScreenshotAtMs = 0L

    /** Cached evidence is only a short-lived convenience between adjacent
     * read-only checks of the SAME accessibility fingerprint. A send always
     * requests new pixels after text has been filled. */
    private fun proofUsable(
        proof: Proof?, displayId: Int, packageName: String, recipient: String,
        fingerprint: String, now: Long,
    ): Boolean = proof != null && now - proof.capturedAtMs in 0..1_000 &&
        proof.displayId == displayId && proof.packageName == packageName &&
        proof.recipient == recipient && proof.fingerprint == fingerprint

    /** Android may throttle rapid AccessibilityService.takeScreenshot calls.
     * A second READ-ONLY capture can be attempted after an interval; there
     * is never an implicit retry of any tap, input, or sending action. */
    private suspend fun captureRateLimited(displayId: Int): Bitmap? {
        repeat(2) { attempt ->
            val gap = 460 - (SystemClock.uptimeMillis() - lastScreenshotAtMs)
            if (gap > 0) delay(gap)
            lastScreenshotAtMs = SystemClock.uptimeMillis()
            try {
                return LuluAccessibilityService.captureBitmap(displayId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (attempt == 1) return null
            }
        }
        return null
    }

    /** Check the verified app window before and after reading new pixels.
     * Fresh evidence is mandatory just before an irreversible send click. */
    suspend fun matches(
        displayId: Int, packageName: String, recipient: String,
        forceFresh: Boolean = false,
        frameSource: suspend () -> Bitmap? = { null },
    ): Boolean {
        if (displayId <= 0 || !LuluVirtualChatSendPolicy.supports(packageName) ||
            !LuluVirtualChatSendPolicy.validRecipient(recipient)) return false
        return withTimeoutOrNull(6_000) {
            screenshotGate.withLock {
                val before = withContext(Dispatchers.Main) {
                    if (LuluAccessibilityService.virtualWindowStatus(displayId, packageName)
                            .optString("kind") != "target") return@withContext ""
                    LuluAccessibilityService.virtualChatWindowIdentity(displayId, packageName)
                }
                if (before.isBlank()) return@withLock false
                if (!forceFresh && proofUsable(latestProof, displayId, packageName,
                        recipient, before, SystemClock.uptimeMillis())) return@withLock true
                latestProof = null
                val screenshot = frameSource() ?: captureRateLimited(displayId)
                    ?: return@withLock false
                val recognized = try {
                    screenshotHasTitle(screenshot, packageName, recipient)
                } finally {
                    screenshot.recycle()
                }
                if (!recognized) return@withLock false
                val stillSame = withContext(Dispatchers.Main) {
                    LuluAccessibilityService.virtualWindowStatus(displayId, packageName)
                        .optString("kind") == "target" &&
                        LuluAccessibilityService.virtualChatWindowIdentity(displayId, packageName) == before
                }
                if (stillSame) latestProof = Proof(
                    displayId, packageName, recipient, before, SystemClock.uptimeMillis())
                stillSame
            }
        } ?: false
    }
}
