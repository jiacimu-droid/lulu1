package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.ai.ScopedModelSelections
import com.jiacimu.lulu.ai.VisionModelService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

enum class MomentAuthorType { User, Character }
enum class MomentImageUnderstandingStatus { None, Pending, Ready, Failed }

data class MomentComment(
    val id: String = UUID.randomUUID().toString(),
    val characterId: String,
    val content: String,
    val createdAt: Instant = Instant.now(),
    val replyToCommentId: String? = null,
    val replyToCharacterId: String? = null,
)

data class MomentPost(
    val id: String = UUID.randomUUID().toString(),
    val authorType: MomentAuthorType,
    val authorCharacterId: String? = null,
    val content: String,
    val createdAt: Instant = Instant.now(),
    val likedCharacterIds: Set<String> = emptySet(),
    val comments: List<MomentComment> = emptyList(),
    val imageUri: String? = null,
    val imageDescription: String = "",
    val imageUnderstandingStatus: MomentImageUnderstandingStatus = MomentImageUnderstandingStatus.None,
    val imageUnderstandingAttempts: Int = 0,
    val imageUnderstandingError: String = "",
    /** Latest actual post/comment/like change, for each friend's phone red dot. */
    val lastActivityAt: Instant = createdAt,
)

object MomentsStore {
    private const val PREFS_NAME = "lulu_moments"
    private const val KEY_POSTS = "posts_v1"
    private const val KEY_UNREAD_CHARACTER_IDS = "unread_character_post_ids_v1"
    private const val USER_COMMENTER_ID = "__user__"
    private const val MAX_IMAGE_UNDERSTANDING_ATTEMPTS = 3
    private val IMAGE_RETRY_DELAYS_MS = longArrayOf(5_000L, 30_000L)

    private data class ReactionPlan(
        val wantsLike: Boolean,
        val comment: String,
    )

    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    private val mutablePosts = MutableStateFlow<List<MomentPost>>(emptyList())
    val posts: StateFlow<List<MomentPost>> = mutablePosts.asStateFlow()
    private val mutableUnreadCharacterPosts = MutableStateFlow(0)
    val unreadCharacterPosts: StateFlow<Int> = mutableUnreadCharacterPosts.asStateFlow()
    private val socialScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val imageLocks = mutableMapOf<String, Mutex>()

    @Synchronized
    fun initialize(context: Context) {
        val application = context.applicationContext
        // Private chat receipts must use the same app instance as the feed.
        if (prefs != null && appContext === application) return
        appContext = application
        MomentFriendAccess.initialize(application)
        prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        mutablePosts.value = decode(prefs?.getString(KEY_POSTS, null))
        refreshUnreadCount()
        // One-time migration: earlier releases broadcast every Moment into
        // every character's memory even if there was no friendship. Remove
        // only those per-viewer projections; original posts remain intact.
        if (prefs?.getBoolean("acl_timeline_migrated_v1", false) != true) {
            MigratedDomainStores.characters.settings.value.keys.forEach(::scrubHiddenTimeline)
            prefs?.edit()?.putBoolean("acl_timeline_migrated_v1", true)?.commit()
        }
        resumeImageUnderstanding()
    }

    /** Remove cached projections of posts the actor no longer has a right to
     * read. This never deletes the owner's actual post or another friend's
     * copy; adding a friend again exposes the post through the ACL feed.
     */
    fun scrubHiddenTimeline(viewer: String) {
        if (viewer.isBlank()) return
        mutablePosts.value.filterNot { MomentFriendAccess.canView(it, viewer) }
            .forEach { post ->
                SharedExperienceTimeline.deleteEvent("moment-${post.id}-$viewer")
                SharedExperienceTimeline.deleteEvent("moment-image-understanding-${post.id}-$viewer")
                // Losing feed access is not withdrawal of the viewer's own
                // previously committed actions. Explicit unlike/post/account
                // deletion still retracts those exact action evidence IDs.
                (post.likedCharacterIds + USER_COMMENTER_ID).forEach { liker ->
                    SharedExperienceTimeline.deleteEvent("moment-visible-like-${post.id}-$liker-$viewer")
                }
                post.comments.forEach { comment ->
                    if (comment.characterId != viewer)
                        SharedExperienceTimeline.deleteEvent("moment-public-comment-${comment.id}-$viewer")
                    SharedExperienceTimeline.deleteEvent("moment-user-comment-${comment.id}-$viewer")
                    if (comment.characterId != viewer)
                        SharedExperienceTimeline.deleteEvent("moment-comment-${comment.id}-$viewer")
                }
            }
    }

    /** Read only the posts and comments actually present in this rendered feed snapshot.
     * A later reply on the same post cannot be swallowed by an earlier read callback. */
    @Synchronized
    fun markVisiblePostsSeen(observed: List<MomentPost>) {
        val store = prefs ?: return
        val current = store.getStringSet(KEY_UNREAD_CHARACTER_IDS, emptySet()).orEmpty()
        val visible = observed.filter { MomentFriendAccess.canView(it, MomentFriendAccess.OWNER) }
        val remaining = MomentOwnerUnread.markViewed(current, visible)
        if (remaining != current) {
            check(store.edit().putStringSet(KEY_UNREAD_CHARACTER_IDS, remaining).commit()) {
                "Failed to persist the owner's Moments read receipt"
            }
        }
        mutableUnreadCharacterPosts.value = remaining.size
    }

    fun publishUser(
        content: String,
        imageUri: String? = null,
        imageDescription: String = "",
    ): MomentPost? {
        val clean = content.trim()
        val cleanImage = imageUri.normalizedMomentImageUri()
        if (clean.isBlank() && cleanImage == null) return null
        val cleanDescription = imageDescription.trim().take(1_800)
        val post = MomentPost(
            authorType = MomentAuthorType.User,
            content = clean.take(2_000),
            imageUri = cleanImage,
            imageDescription = cleanDescription,
            imageUnderstandingStatus = initialImageStatus(cleanImage, cleanDescription),
        )
        savePost(post)
        recordForAllCharacters(post, UserProfileContext.displayLabel())
        offerResidentFeedActivity(post, MomentFriendAccess.OWNER, requestReview = true)
        socialScope.launch { processImageUnderstanding(post.id) }
        return post
    }

    fun publishCharacter(
        characterId: String,
        content: String,
        imageUri: String? = null,
        imageDescription: String = "",
        requestPeerReview: Boolean = true,
    ): MomentPost? {
        val clean = content.trim()
        val cleanImage = imageUri.normalizedMomentImageUri()
        if (characterId.isBlank() || (clean.isBlank() && cleanImage == null)) return null
        val cleanDescription = imageDescription.trim().take(1_800)
        val post = MomentPost(
            authorType = MomentAuthorType.Character,
            authorCharacterId = characterId,
            content = clean,
            imageUri = cleanImage,
            imageDescription = cleanDescription,
            imageUnderstandingStatus = initialImageStatus(cleanImage, cleanDescription),
        )
        // mutate() commits the post and its unread activity in the same durable transaction.
        savePost(post)
        appContext?.let { PrivateLifeChatReceipt.moment(it, post) }
        val name = MigratedDomainStores.characters.get(characterId).displayName
        recordForAllCharacters(post, name)
        offerResidentFeedActivity(post, characterId, requestReview = requestPeerReview)
        socialScope.launch { processImageUnderstanding(post.id) }
        return post
    }

    /** Feed changes persist first; only personal opt-in may request perception. */
    private fun offerResidentFeedActivity(post: MomentPost, actorId: String, requestReview: Boolean) {
        val context = appContext ?: return
        if (!requestReview) return
        MigratedDomainStores.characters.settings.value.keys.forEach { viewer ->
            if (viewer == actorId || !MomentFriendAccess.canView(post, viewer) ||
                !CharacterPhoneInbox.momentsNotify(context, viewer)) return@forEach
            if (viewer.startsWith("resident:") &&
                !CompanionOnlineStore.renewResidentWindow(context, viewer, post.lastActivityAt)) return@forEach
            runCatching {
                ProactivePerceptionScheduler.scheduleMomentsNotice(context, viewer, post)
            }.onFailure { android.util.Log.w("Moments", "Feed notification remains unread", it) }
        }
    }

    /** An explicit owner request reaches only genuine friends, never unrelated characters. */
    fun requestCharactersReact(postId: String) {
        socialScope.launch {
            processImageUnderstanding(postId)
            letCharactersReact(postId)
        }
    }

    fun retryImageUnderstanding(postId: String) {
        socialScope.launch { processImageUnderstanding(postId, force = true) }
    }

    private fun resumeImageUnderstanding() {
        mutablePosts.value
            .filter { post ->
                !post.imageUri.isNullOrBlank() &&
                    post.imageUnderstandingStatus != MomentImageUnderstandingStatus.Ready &&
                    post.imageUnderstandingAttempts < MAX_IMAGE_UNDERSTANDING_ATTEMPTS
            }
            .forEach { post ->
                socialScope.launch {
                    // Image understanding only updates the persisted post.
                    // Friends notice its changed activity on their next phone
                    // perception; an image retry must not summon a separate
                    // autonomous social-reaction model.
                    processImageUnderstanding(post.id)
                }
            }
    }

    private suspend fun processImageUnderstanding(postId: String, force: Boolean = false) {
        val mutex = synchronized(imageLocks) { imageLocks.getOrPut(postId) { Mutex() } }
        mutex.withLock {
            if (force) {
                mutate { current ->
                    current.map { post ->
                        if (post.id != postId || post.imageUri.isNullOrBlank()) post
                        else post.copy(
                            imageUnderstandingStatus = MomentImageUnderstandingStatus.Pending,
                            imageUnderstandingAttempts = 0,
                            imageUnderstandingError = "",
                        )
                    }
                }
            }
            while (true) {
                val current = mutablePosts.value.firstOrNull { it.id == postId } ?: return@withLock
                val imageUri = current.imageUri.normalizedMomentImageUri() ?: return@withLock
                if (current.imageUnderstandingStatus == MomentImageUnderstandingStatus.Ready && current.imageDescription.isNotBlank()) {
                    return@withLock
                }
                if (current.imageUnderstandingAttempts >= MAX_IMAGE_UNDERSTANDING_ATTEMPTS) return@withLock
                val context = appContext ?: return@withLock
                val attempt = current.imageUnderstandingAttempts + 1
                mutate { posts ->
                    posts.map { post ->
                        if (post.id == postId) post.copy(
                            imageUnderstandingStatus = MomentImageUnderstandingStatus.Pending,
                            imageUnderstandingAttempts = attempt,
                            imageUnderstandingError = "",
                        ) else post
                    }
                }
                val result = VisionModelService.describeImage(context, imageUri, current.content)
                if (result.isSuccess) {
                    val description = result.getOrThrow().trim().take(1_800)
                    mutate { posts ->
                        posts.map { post ->
                            if (post.id == postId) post.copy(
                                imageDescription = description,
                                imageUnderstandingStatus = MomentImageUnderstandingStatus.Ready,
                                imageUnderstandingError = "",
                            ) else post
                        }
                    }
                    mutablePosts.value.firstOrNull { it.id == postId }?.let(::recordImageUnderstandingForAllCharacters)
                    return@withLock
                }
                val error = result.exceptionOrNull()?.message.orEmpty().ifBlank { "识图失败" }.take(500)
                mutate { posts ->
                    posts.map { post ->
                        if (post.id == postId) post.copy(
                            imageUnderstandingStatus = MomentImageUnderstandingStatus.Failed,
                            imageUnderstandingError = error,
                        ) else post
                    }
                }
                if (attempt >= MAX_IMAGE_UNDERSTANDING_ATTEMPTS) return@withLock
                delay(IMAGE_RETRY_DELAYS_MS.getOrElse(attempt - 1) { IMAGE_RETRY_DELAYS_MS.last() })
            }
        }
    }

    private fun recordImageUnderstandingForAllCharacters(post: MomentPost) {
        if (post.imageDescription.isBlank()) return
        val authorName = postAuthorName(post)
        // New image descriptions update the shared post. Friends see them
        // when their phones are read, not as immediate mental observations.
        listOfNotNull(post.authorCharacterId).forEach { characterId ->
            SharedExperienceTimeline.record(
                eventId = "moment-image-understanding-${post.id}-$characterId",
                characterId = characterId,
                channel = "朋友圈",
                speaker = "系统识图",
                content = "【${authorName}朋友圈配图的识别补充】${post.imageDescription}",
                occurredAt = Instant.now(),
            )
        }
    }

    suspend fun letCharactersReact(postId: String) {
        val post = mutablePosts.value.firstOrNull { it.id == postId && it.authorType == MomentAuthorType.User } ?: return
        val candidates = MigratedDomainStores.characters.settings.value.values
            .filter { MomentFriendAccess.canView(post, it.characterId) }
            .sortedBy(CharacterSettings::displayName)
        candidates.filterNot { it.characterId.startsWith("resident:") }.forEach { character ->
            CompanionOnlineStore.wakeCharacter(
                characterId = character.characterId,
                reason = CompanionOnlineReason.MomentsWake,
                trigger = "用户发布朋友圈并呼唤角色来看",
                perceiveNow = false,
            )
        }
        candidates.filterNot { it.characterId.startsWith("resident:") }.forEach { character ->
            runIndependentReaction(post, character, UserProfileContext.displayLabel())
        }
        offerResidentFeedActivity(post, MomentFriendAccess.OWNER, requestReview = true)
    }

    private suspend fun runIndependentReaction(
        post: MomentPost,
        character: CharacterSettings,
        authorName: String,
    ) {
        if (!MomentFriendAccess.canView(post, character.characterId)) return
        // A reply decision may take seconds. Recheck access after generation:
        // unfriending while a model call is pending must not leak reactions.
        val socialMemoryRequest = UnifiedMemoryRequest(
            currentInput = momentContext(post),
            sceneContext = "朋友圈原帖，作者：$authorName",
            taskIntent = "当前角色独立判断是否点赞、评论，或者只看不回应",
        )
        // This is the character's ONE real social decision: the shared Full
        // gateway assembles its identity, relationship, recent lived evidence,
        // inner life and source-scoped memories once. Do not prefetch another
        // competing "social personality" prompt or pay for duplicate recall.
        val nativeConnection = if (character.characterId.startsWith("resident:"))
            runCatching { ScopedModelSelections.residentSocialConnection() }
                .getOrNull() else null
        if (character.characterId.startsWith("resident:") && nativeConnection == null) return
        val reactionReply = LuluAiServices.gateway.generate(
            characterId = character.characterId,
            facts = buildString {
                appendLine("【朋友圈原帖】")
                appendLine("作者：$authorName")
                appendLine("作者类型：${if (post.authorType == MomentAuthorType.User) "用户" else "角色"}")
                appendLine(momentContext(post))
                val latest = mutablePosts.value.firstOrNull { it.id == post.id } ?: post
                if (latest.comments.isNotEmpty() || latest.likedCharacterIds.isNotEmpty()) {
                    appendLine("【已发生的好友可见互动｜不是你自己的决定】")
                    val likerNames = latest.likedCharacterIds.map { liker ->
                        if (liker == USER_COMMENTER_ID) UserProfileContext.displayLabel()
                        else MigratedDomainStores.characters.get(liker).displayName
                    }
                    if (likerNames.isNotEmpty()) appendLine("目前点赞的人：" + likerNames.take(12).joinToString("、"))
                    latest.comments.takeLast(8).forEach { comment ->
                        val speaker = if (comment.characterId == USER_COMMENTER_ID)
                            UserProfileContext.displayLabel()
                        else MigratedDomainStores.characters.get(comment.characterId).displayName
                        appendLine("- " + speaker + "：" + comment.content.take(260))
                    }
                    appendLine("你可以按本人的感受接其中一句、给原帖点赞评论或不互动；这些都是实有人物的公开留言，不代表你的感受。")
                }
                appendLine()
                appendLine("【当前独立判断的角色】")
                appendLine("characterId=${character.characterId}")
                appendLine("显示名=${character.displayName}")
                // Personal context and presence are supplied by the gateway,
                // never by a separate per-Moments persona/psychology channel.
            },
            instruction = """
                你就是当前这个角色。有真实好友发布了这条只有好友可见的动态，你获得了一次查看它的机会。请按本人性格、关系、经历和此刻心情独立决定怎么做。已读到正文不等于必须互动，更不等于自动喜欢。别人评论与点赞全部可见，不限共同好友。

                只返回一个 JSON 对象，不要代码块、解释或旁白：
                {"action":"none|like|comment|like_comment","comment":"评论正文；不评论时留空"}

                规则：
                1. none、只点赞、只评论、点赞并评论都是真实有效的选择。关系不好、不想搭理或觉得没必要时可以 none。
                2. 不要因为用户呼唤了你，就机械地表示“看到了”；行动必须符合这个角色本人。
                3. 如果评论，应像真实社交软件里的自然短评论，可以接梗、关心、吐槽，也可以只写很短一句；不写角色名标签或规则说明。
                4. 如果有配图描述，那是实际可见的信息，可以回应画面细节；如果状态说明识图仍在处理或失败，禁止猜测画面。
                5. 只根据原帖、本人资料和真实经历判断，不要虚构用户未提供的身体、环境或私密设备状态。
            """.trimIndent(),
            source = "朋友圈独立感知",
            capturePrivateMoment = true,
            title = "${character.displayName}查看朋友圈",
            maxTokens = 600,
            usage = ModelUsage.Chat,
            contextMode = CompanionContextMode.Full,
            connectionOverride = nativeConnection,
            memoryRequest = socialMemoryRequest,
        ).getOrNull() ?: return

        val plan = parseReactionPlan(reactionReply.text) ?: return
        val visiblePost = mutablePosts.value.firstOrNull { it.id == post.id } ?: return
        if (!MomentFriendAccess.canView(visiblePost, character.characterId) ||
            momentContext(visiblePost) != momentContext(post)) return
        CharacterObservedMoment.recordScene(character.characterId, reactionReply, "朋友圈", post.id,
            "read", "本人看到了${authorName}在朋友圈发布的内容：${momentContext(post).take(350)}", plan.comment)
        if (plan.wantsLike) addCharacterLike(post, character, authorName)
        if (plan.comment.isNotBlank()) addCharacterComment(post, character, authorName,
            plan.comment, automaticReaction = true)
    }

    private fun parseReactionPlan(raw: String): ReactionPlan? = runCatching {
        val clean = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
            .let { value ->
                val start = value.indexOf('{')
                val end = value.lastIndexOf('}')
                if (start >= 0 && end > start) value.substring(start, end + 1) else value
            }
        val item = JSONObject(clean)
        val action = item.optString("action").trim().lowercase()
        if (action !in setOf("none", "like", "comment", "like_comment", "comment_like")) return@runCatching null
        val wantsLike = action == "like" || action == "like_comment" || action == "comment_like"
        val wantsComment = action == "comment" || action == "like_comment" || action == "comment_like"
        val comment = if (wantsComment) {
            item.optString("comment").trim().removePrefix("评论：").removeSurrounding("\"").take(300)
        } else {
            ""
        }
        ReactionPlan(wantsLike = wantsLike, comment = comment)
    }.getOrNull()

    private fun addCharacterLike(post: MomentPost, character: CharacterSettings, authorName: String) {
        val currentPost = mutablePosts.value.firstOrNull { it.id == post.id } ?: return
        if (character.characterId in currentPost.likedCharacterIds) return
        mutate { current ->
            current.map { item ->
                if (item.id == post.id) item.copy(likedCharacterIds = item.likedCharacterIds + character.characterId) else item
            }
        }
        SharedExperienceTimeline.record(
            eventId = "moment-like-${post.id}-${character.characterId}",
            characterId = character.characterId,
            channel = "朋友圈",
            speaker = character.displayName,
            content = "给${authorName}的朋友圈点了赞：${momentContext(post).take(420)}",
            occurredAt = Instant.now(),
        )
        // The author's phone gets a red dot from the persisted like change.
        // Do not insert awareness into sleeping friends' private memories.
    }

    private fun addCharacterComment(
        post: MomentPost,
        character: CharacterSettings,
        authorName: String,
        content: String,
        replyToCommentId: String? = null,
        automaticReaction: Boolean = false,
    ): MomentComment? {
        val clean = content.trim().take(300)
        if (clean.isBlank()) return null
        val currentPost = mutablePosts.value.firstOrNull { it.id == post.id } ?: return null
        if (!MomentFriendAccess.canView(currentPost, character.characterId)) return null
        val target = replyToCommentId?.let { id ->
            currentPost.comments.firstOrNull { it.id == id } ?: return null
        }
        val comment = MomentComment(characterId = character.characterId, content = clean,
            replyToCommentId = target?.id, replyToCharacterId = target?.characterId)
        var saved = false
        mutate { current ->
            current.map { item ->
                when {
                    item.id != post.id -> item
                    target != null && target !in item.comments -> item
                    // Reopening the automatic reaction UI does not repeat its
                    // original top-level comment. Explicit tool choices may
                    // continue the conversation, including another top-level turn.
                    automaticReaction && item.comments.any {
                        it.characterId == character.characterId && it.replyToCommentId == null
                    } -> item
                    else -> item.copy(comments = item.comments + comment).also { saved = true }
                }
            }
        }
        if (!saved) return null
        val replying = if (target == null) "评论了${authorName}的朋友圈"
            else "回复了评论 commentId=${target.id}（${target.content.take(120)}）"
        recordPublicCommentForAllCharacters(
            post = post,
            comment = comment,
            speakerName = character.displayName,
            timelineText = "【公开评论】$replying：${comment.content}",
        )
        return comment
    }

    /** Model-selected, real actor-owned actions. Never infer consent from
     * sharing-urge, red dots or friendship; the caller must execute a tool.
     */
    fun likeAsCharacter(postId: String, actorId: String): Boolean {
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return false
        if (actorId == USER_COMMENTER_ID || actorId == MomentFriendAccess.OWNER ||
            !MomentFriendAccess.canView(post, actorId)) return false
        if (actorId in post.likedCharacterIds) return true
        val actor = MigratedDomainStores.characters.settings.value[actorId] ?: return false
        addCharacterLike(post, actor, postAuthorName(post))
        return actorId in (mutablePosts.value.firstOrNull { it.id == postId }?.likedCharacterIds ?: emptySet())
    }

    fun commentAsCharacter(postId: String, actorId: String, content: String,
        replyToCommentId: String? = null, requestPeerReview: Boolean = true): MomentComment? {
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return null
        if (actorId == USER_COMMENTER_ID || actorId == MomentFriendAccess.OWNER ||
            !MomentFriendAccess.canView(post, actorId)) return null
        val actor = MigratedDomainStores.characters.settings.value[actorId] ?: return null
        val comment = addCharacterComment(post, actor, postAuthorName(post), content,
            replyToCommentId?.trim()?.takeIf(String::isNotBlank)) ?: return null
        mutablePosts.value.firstOrNull { it.id == postId }?.let {
            offerResidentFeedActivity(it, actorId, requestReview = requestPeerReview)
        }
        return comment
    }

    /**
     * The owner is explicitly operating another account from the phone viewer.
     * This is an account action, NOT the character autonomously choosing to like.
     * The original post remains the only authoritative like collection.
     */
    @Synchronized fun toggleInspectedCharacterLike(postId: String, characterId: String): Boolean {
        if (characterId.isBlank() || characterId == USER_COMMENTER_ID ||
            characterId == MomentFriendAccess.OWNER) return false
        val character = MigratedDomainStores.characters.settings.value[characterId] ?: return false
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return false
        if (!MomentFriendAccess.canView(post, characterId)) return false
        val adding = characterId !in post.likedCharacterIds
        mutate { current ->
            current.map { item ->
                if (item.id != postId) item else item.copy(likedCharacterIds =
                    if (adding) item.likedCharacterIds + characterId
                    else item.likedCharacterIds - characterId)
            }
        }
        if (adding) {
            SharedExperienceTimeline.record(
                eventId = "moment-like-$postId-$characterId",
                characterId = characterId, channel = "朋友圈",
                speaker = UserProfileContext.displayLabel(),
                content = "主人使用${character.displayName}的手机，代其给${postAuthorName(post)}的朋友圈点赞（不是角色自主决定）：${momentContext(post).take(420)}",
                source = "owner-on-behalf",
                evidenceKind = EventEvidenceKind.Observation,
                occurredAt = Instant.now(), triggerExtraction = false,
            )
        } else {
            SharedExperienceTimeline.deleteEvent("moment-like-$postId-$characterId")
            MigratedDomainStores.characters.settings.value.keys.forEach { viewer ->
                SharedExperienceTimeline.deleteEvent("moment-visible-like-$postId-$characterId-$viewer")
            }
        }
        return true
    }

    fun toggleUserLike(postId: String, characterId: String = USER_COMMENTER_ID) {
        if (characterId != USER_COMMENTER_ID) return // the public UI is the owner's control
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return
        if (!MomentFriendAccess.canView(post, MomentFriendAccess.OWNER)) return
        val adding = characterId !in post.likedCharacterIds
        mutate { current ->
            current.map { post ->
                if (post.id != postId) post else post.copy(
                    likedCharacterIds = if (characterId in post.likedCharacterIds) {
                        post.likedCharacterIds - characterId
                    } else {
                        post.likedCharacterIds + characterId
                    },
                )
            }
        }
        // The like is persisted on the post. Friends perceive the change on
        // their own phone next time they wake, not during the author's UI tap.
    }

    fun addUserComment(postId: String, content: String): MomentComment? {
        val clean = content.trim().take(500)
        if (clean.isBlank()) return null
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return null
        if (!MomentFriendAccess.canView(post, MomentFriendAccess.OWNER)) return null
        val comment = MomentComment(characterId = USER_COMMENTER_ID, content = clean)
        mutate { current ->
            current.map { item -> if (item.id == postId) item.copy(comments = item.comments + comment) else item }
        }
        val authorName = postAuthorName(post)
        recordPublicCommentForAllCharacters(
            post = post,
            comment = comment,
            speakerName = UserProfileContext.displayLabel(),
            timelineText = "【公开评论】评论了${authorName}的朋友圈：$clean",
        )
        mutablePosts.value.firstOrNull { it.id == postId }?.let {
            offerResidentFeedActivity(it, MomentFriendAccess.OWNER, requestReview = true)
        }
        return comment
    }

    /** The UI keeps historic comments. A comment's old author is not, by itself,
     * permission to send them new timeline evidence. Both people must still
     * have the post author's permission; they need not be each other's friends.
     */
    fun addUserReply(postId: String, replyToCommentId: String, content: String): MomentComment? {
        val clean = content.trim().take(500)
        if (clean.isBlank()) return null
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return null
        val target = post.comments.firstOrNull { it.id == replyToCommentId } ?: return null
        val recipient = target.characterId
        if (recipient == USER_COMMENTER_ID || recipient == MomentFriendAccess.OWNER) return null
        val acl = MomentFriendAccess.revisions.value
        if (!MomentFriendAccess.canView(post, MomentFriendAccess.OWNER) ||
            !MomentFriendAccess.canView(post, recipient)) return null
        val comment = MomentComment(
            characterId = USER_COMMENTER_ID,
            content = clean,
            replyToCommentId = target.id,
            replyToCharacterId = recipient,
        )
        // Read only published snapshots here. Never acquire the friendship,
        // feed or resident monitors from inside the timeline writer.
        fun current(): MomentPost? {
            val roles = MigratedDomainStores.characters
            if (roles.isDeleted(recipient) || recipient !in roles.settings.value) return null
            if (post.authorType == MomentAuthorType.Character) {
                val author = post.authorCharacterId ?: return null
                if (roles.isDeleted(author) || author !in roles.settings.value) return null
            }
            return mutablePosts.value.firstOrNull {
                it.id == postId && it.authorType == post.authorType &&
                    it.authorCharacterId == post.authorCharacterId && target in it.comments &&
                    MomentFriendAccess.revisions.value == acl
            }
        }
        synchronized(this) {
            if (current() == null) return null
            mutate { posts ->
                posts.map { if (it.id == postId) it.copy(comments = it.comments + comment) else it }
            }
        }
        // An ACL or post change can win while the durable comment is being
        // saved or while waiting for a previous timeline write. Never turn a
        // stale projection into a new private memory, including after regrant.
        synchronized(SharedExperienceTimeline) {
            if (current()?.comments?.contains(comment) == true) {
                recordUserCommentForCharacter(
                    comment = comment,
                    characterId = recipient,
                    timelineText = "【定向回复】回复了你在朋友圈的评论“${target.content.take(180)}”：$clean",
                )
            }
        }
        mutablePosts.value.firstOrNull { it.id == postId && comment in it.comments }?.let {
            offerResidentFeedActivity(it, MomentFriendAccess.OWNER, requestReview = true)
        }
        return comment
    }

    private fun recordUserCommentForCharacter(
        comment: MomentComment,
        characterId: String,
        timelineText: String,
    ) {
        SharedExperienceTimeline.record(
            eventId = "moment-user-comment-${comment.id}-$characterId",
            characterId = characterId,
            channel = "朋友圈",
            speaker = UserProfileContext.displayLabel(),
            content = timelineText,
            occurredAt = comment.createdAt,
        )
    }

    private fun recordPublicCommentForAllCharacters(
        post: MomentPost,
        comment: MomentComment,
        speakerName: String,
        timelineText: String,
    ) {
        // Record this comment as a real act of its author. Other characters
        // receive a phone red dot instead of an instantaneous mental memory.
        listOfNotNull(comment.characterId.takeUnless { it == USER_COMMENTER_ID })
            .forEach { characterId ->
            SharedExperienceTimeline.record(
                eventId = "moment-public-comment-${comment.id}-$characterId",
                characterId = characterId,
                channel = "朋友圈",
                speaker = speakerName,
                content = timelineText,
                occurredAt = comment.createdAt,
            )
        }
    }

    private suspend fun replyToUserComment(postId: String, commentId: String, responderId: String) {
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return
        if (!MomentFriendAccess.canView(post, responderId)) return
        val userComment = post.comments.firstOrNull {
            it.id == commentId && it.characterId == USER_COMMENTER_ID
        } ?: return
        if (post.comments.any { it.characterId == responderId && it.replyToCommentId == commentId }) return

        CompanionOnlineStore.wakeCharacter(
            characterId = responderId,
            reason = CompanionOnlineReason.MomentsWake,
            trigger = "用户在朋友圈评论区呼唤角色",
            perceiveNow = false,
        )

        val responder = MigratedDomainStores.characters.get(responderId)
        val repliedComment = userComment.replyToCommentId?.let { id -> post.comments.firstOrNull { it.id == id } }
        val postAuthorName = postAuthorName(post)
        val modelReply = LuluAiServices.gateway.generate(
            characterId = responderId,
            facts = buildString {
                appendLine("朋友圈原帖作者：$postAuthorName")
                appendLine("朋友圈原帖：${momentContext(post)}")
                when {
                    repliedComment?.characterId == responderId -> {
                        appendLine("你先前在这条朋友圈下面写过：${repliedComment.content}")
                        appendLine("${UserProfileContext.displayLabel()}刚刚直接回复你这条评论：${userComment.content}")
                    }
                    post.authorCharacterId == responderId -> {
                        appendLine("这是你自己发布的朋友圈。")
                        appendLine("${UserProfileContext.displayLabel()}刚刚在你的朋友圈下面评论：${userComment.content}")
                    }
                    else -> {
                        appendLine("${UserProfileContext.displayLabel()}刚刚在这条朋友圈评论区里直接回复你：${userComment.content}")
                    }
                }
                if (post.comments.isNotEmpty()) {
                    appendLine("最近评论区上下文：")
                    post.comments.takeLast(10).forEach { item ->
                        val speaker = when (item.characterId) {
                            USER_COMMENTER_ID -> UserProfileContext.displayLabel()
                            else -> MigratedDomainStores.characters.get(item.characterId).displayName
                        }
                        val target = when (item.replyToCharacterId) {
                            USER_COMMENTER_ID -> UserProfileContext.displayLabel()
                            null -> null
                            else -> MigratedDomainStores.characters.get(item.replyToCharacterId).displayName
                        }
                        appendLine(
                            if (target.isNullOrBlank()) "- $speaker：${item.content.take(260)}"
                            else "- $speaker 回复 $target：${item.content.take(260)}",
                        )
                    }
                }
            },
            instruction = """
                这是朋友圈评论区里正在发生的真实一对一互动。你已经上线并看见用户刚刚对你的评论或回复，但看见不等于必须回应。
                如果原帖不是你发的，也不要把原帖说成自己的；你只是正在那个评论区里继续和用户说话。
                只返回 JSON：{"action":"reply|silent","text":"决定回复时的正文，否则留空"}
                是否回复由你的人设、关系、情绪和这条内容决定。回复要短、自然，可以接梗、回答、反问或只回一句，不扩写成聊天长文。
                不替其他角色说话，不写角色名，不写“回复：”标签，不解释规则。
            """.trimIndent(),
            source = "朋友圈单独回复",
            capturePrivateMoment = true,
            title = "${responder.displayName}回复朋友圈评论",
            maxTokens = 180,
            usage = ModelUsage.Chat,
        ).getOrNull() ?: return
        val replyText = modelReply.text.let { raw ->
            runCatching {
                val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                val start = clean.indexOf('{')
                val end = clean.lastIndexOf('}')
                val json = JSONObject(if (start >= 0 && end > start) clean.substring(start, end + 1) else clean)
                if (json.optString("action").trim().lowercase() == "reply") {
                    json.optString("text").trim().removeSurrounding("\"").take(300)
                } else {
                    ""
                }
            }.getOrDefault("")
        }
        val latestPost = mutablePosts.value.firstOrNull { it.id == postId } ?: return
        if (!MomentFriendAccess.canView(latestPost, responderId) || userComment !in latestPost.comments) return
        val accepted = ModelStructuredOutput.objectOrNull(modelReply.text)?.optString("action")
        if (accepted == "reply" || accepted == "silent") {
            CharacterObservedMoment.recordScene(responderId, modelReply, "朋友圈", postId,
                "comment-$commentId", "本人看到用户在评论区说：${userComment.content.take(360)}", replyText)
        }
        commitUserCommentReply(postId, commentId, responderId, replyText)
    }

    /** Commit a generated reply only against a still-existing owner comment.
     * The model can take seconds; deletion or another completed reply may win.
     * No action evidence may be emitted for an uncommitted candidate.
     */
    internal fun commitUserCommentReply(
        postId: String,
        commentId: String,
        responderId: String,
        replyText: String,
    ): MomentComment? {
        if (replyText.isBlank()) return null
        val post = mutablePosts.value.firstOrNull { it.id == postId } ?: return null
        if (!MomentFriendAccess.canView(post, responderId)) return null
        val userComment = post.comments.firstOrNull {
            it.id == commentId && it.characterId == USER_COMMENTER_ID
        } ?: return null
        val directPrivateThread = userComment.replyToCharacterId == responderId
        val responder = MigratedDomainStores.characters.settings.value[responderId] ?: return null
        val reply = MomentComment(
            characterId = responderId,
            content = replyText,
            replyToCommentId = commentId,
            replyToCharacterId = USER_COMMENTER_ID,
        )
        var saved = false
        mutate { current ->
            current.map { item ->
                if (item.id != postId || !MomentFriendAccess.canView(item, responderId) ||
                    userComment !in item.comments ||
                    item.comments.any { it.characterId == responderId && it.replyToCommentId == commentId }) item
                else item.copy(comments = item.comments + reply).also { saved = true }
            }
        }
        if (!saved) return null
        if (directPrivateThread) {
            SharedExperienceTimeline.record(
                eventId = "moment-comment-${reply.id}-$responderId",
                characterId = responderId,
                channel = "朋友圈",
                speaker = responder.displayName,
                content = "【定向回复】回复了${UserProfileContext.displayLabel()}：${reply.content}",
                occurredAt = reply.createdAt,
            )
        } else {
            recordPublicCommentForAllCharacters(
                post = post,
                comment = reply,
                speakerName = responder.displayName,
                timelineText = "【公开评论】回复了${UserProfileContext.displayLabel()}在${postAuthorName(post)}朋友圈下的评论：${reply.content}",
            )
        }
        return reply
    }

    fun delete(postId: String) {
        // Snapshot the same comments that are removed. A reply saved between
        // an unlocked lookup and mutate() would otherwise escape withdrawal.
        val post = synchronized(this) {
            val current = mutablePosts.value.firstOrNull { it.id == postId } ?: return
            mutate { posts -> posts.filterNot { it.id == postId } }
            current
        }
        val characterIds = MigratedDomainStores.characters.settings.value.keys
        characterIds.forEach { characterId ->
            SharedExperienceTimeline.deleteEvent("moment-$postId-$characterId")
            SharedExperienceTimeline.deleteEvent("moment-own-activity-$postId-$characterId")
            SharedExperienceTimeline.deleteEvent("moment-like-$postId-$characterId")
            SharedExperienceTimeline.deleteEvent("moment-image-understanding-$postId-$characterId")
            (post.likedCharacterIds + USER_COMMENTER_ID).forEach { likerId ->
                SharedExperienceTimeline.deleteEvent("moment-visible-like-$postId-$likerId-$characterId")
            }
        }
        post.comments.forEach { comment ->
            deleteTimelineEventsForComment(post, comment, characterIds)
        }
    }

    /** Clears authored posts plus this character's likes/comments and user replies aimed at them. */
    fun clearCharacterData(characterId: String) {
        if (characterId.isBlank()) return
        mutablePosts.value.filter { it.authorCharacterId == characterId }.map(MomentPost::id).forEach(::delete)
        val authoredComments = mutablePosts.value.flatMap { post ->
            post.comments.filter { it.characterId == characterId }.map { comment -> post to comment }
        }
        val userRepliesToCharacter = mutablePosts.value.flatMap { post ->
            post.comments.filter {
                it.characterId == USER_COMMENTER_ID && it.replyToCharacterId == characterId
            }.map { comment -> post to comment }
        }
        mutate { current ->
            current.map { post ->
                post.copy(
                    likedCharacterIds = post.likedCharacterIds - characterId,
                    comments = post.comments.filterNot { comment ->
                        comment.characterId == characterId ||
                            (comment.characterId == USER_COMMENTER_ID && comment.replyToCharacterId == characterId)
                    },
                )
            }
        }
        mutablePosts.value.forEach { post -> SharedExperienceTimeline.deleteEvent("moment-like-${post.id}-$characterId") }
        val allCharacterIds = MigratedDomainStores.characters.settings.value.keys
        authoredComments.forEach { (post, comment) ->
            deleteTimelineEventsForComment(post, comment, allCharacterIds)
        }
        userRepliesToCharacter.forEach { (_, comment) ->
            SharedExperienceTimeline.deleteEvent("moment-user-comment-${comment.id}-$characterId")
        }
    }

    private fun deleteTimelineEventsForComment(
        post: MomentPost,
        comment: MomentComment,
        characterIds: Set<String>,
    ) {
        if (isPrivateDirectedComment(post, comment)) {
            val targetId = when {
                comment.characterId == USER_COMMENTER_ID -> comment.replyToCharacterId
                else -> comment.characterId
            }
            targetId?.let { characterId ->
                if (comment.characterId == USER_COMMENTER_ID) {
                    SharedExperienceTimeline.deleteEvent("moment-user-comment-${comment.id}-$characterId")
                } else {
                    SharedExperienceTimeline.deleteEvent("moment-comment-${comment.id}-$characterId")
                }
            }
        } else {
            characterIds.forEach { characterId ->
                SharedExperienceTimeline.deleteEvent("moment-public-comment-${comment.id}-$characterId")
            }
        }

        if (comment.characterId == USER_COMMENTER_ID) {
            userCommentTargetCharacterId(post, comment)?.let { characterId ->
                SharedExperienceTimeline.deleteEvent("moment-user-comment-${comment.id}-$characterId")
            }
        } else {
            // Tool-authored replies use the actor's public action evidence even
            // when their parent is a directed user comment. Parent shape alone
            // cannot identify which writer produced the saved reply.
            SharedExperienceTimeline.deleteEvent("moment-public-comment-${comment.id}-${comment.characterId}")
            SharedExperienceTimeline.deleteEvent("moment-comment-${comment.id}-${comment.characterId}")
        }
    }

    private fun isPrivateDirectedComment(post: MomentPost, comment: MomentComment): Boolean {
        if (comment.characterId == USER_COMMENTER_ID) return !comment.replyToCharacterId.isNullOrBlank()
        val parentId = comment.replyToCommentId ?: return false
        val parent = post.comments.firstOrNull { it.id == parentId } ?: return false
        return parent.characterId == USER_COMMENTER_ID && parent.replyToCharacterId == comment.characterId
    }

    private fun userCommentTargetCharacterId(post: MomentPost, comment: MomentComment): String? =
        comment.replyToCharacterId?.takeIf { it != USER_COMMENTER_ID } ?: post.authorCharacterId

    private fun postAuthorName(post: MomentPost): String =
        if (post.authorType == MomentAuthorType.User) {
            UserProfileContext.displayLabel()
        } else {
            post.authorCharacterId
                ?.let { MigratedDomainStores.characters.get(it).displayName }
                .orEmpty()
                .ifBlank { "角色" }
        }

    private fun savePost(post: MomentPost) = mutate { current -> listOf(post) + current }

    private fun recordForAllCharacters(post: MomentPost, authorName: String) {
        // Publication belongs to the author now. Every OTHER character first
        // perceives it when looking at their own phone on a later wake.
        // A stored feed is not telepathic knowledge in sleeping minds.
        val context = momentContext(post)
        listOfNotNull(post.authorCharacterId).forEach { characterId ->
            SharedExperienceTimeline.record(
                eventId = "moment-${post.id}-$characterId",
                characterId = characterId,
                channel = "朋友圈",
                speaker = authorName,
                content = context,
                occurredAt = post.createdAt,
                source = when {
                    post.authorType == MomentAuthorType.User -> "moment:user"
                    post.authorCharacterId == characterId -> "moment:self"
                    else -> "moment:other_character"
                },
                evidenceKind = if (post.authorType == MomentAuthorType.User)
                    EventEvidenceKind.UserStatement else EventEvidenceKind.CharacterStatement,
            )
        }
    }

    private fun momentContext(post: MomentPost): String = buildString {
        if (post.content.isNotBlank()) append(post.content)
        when {
            post.imageDescription.isNotBlank() -> {
                if (isNotEmpty()) append("\n")
                append("[配图：${post.imageDescription}]")
            }
            !post.imageUri.isNullOrBlank() && post.imageUnderstandingStatus == MomentImageUnderstandingStatus.Pending -> {
                if (isNotEmpty()) append("\n")
                append("[这条朋友圈带有一张图片，图片正在后台识别；当前不要猜测画面内容]")
            }
            !post.imageUri.isNullOrBlank() && post.imageUnderstandingStatus == MomentImageUnderstandingStatus.Failed -> {
                if (isNotEmpty()) append("\n")
                append("[这条朋友圈带有一张图片，但识图暂时失败；当前不要猜测画面内容]")
            }
            !post.imageUri.isNullOrBlank() -> {
                if (isNotEmpty()) append("\n")
                append("[这条朋友圈带有一张图片，但当前没有可用的识图描述]")
            }
        }
    }.ifBlank { "[朋友圈图片]" }

    /** Friendship changes must update badge visibility without marking activities as read. */
    fun refreshOwnerUnreadVisibility() = refreshUnreadCount()

    @Synchronized
    private fun refreshUnreadCount() {
        val store = prefs ?: return
        val current = store.getStringSet(KEY_UNREAD_CHARACTER_IDS, emptySet()).orEmpty()
        val valid = MomentOwnerUnread.reconcile(current, mutablePosts.value) {
            MomentFriendAccess.canView(it, MomentFriendAccess.OWNER)
        }
        if (valid != current) {
            check(store.edit().putStringSet(KEY_UNREAD_CHARACTER_IDS, valid).commit()) {
                "Failed to persist Moments unread migration"
            }
        }
        mutableUnreadCharacterPosts.value = valid.size
    }

    @Synchronized private fun mutate(transform: (List<MomentPost>) -> List<MomentPost>) {
        val before = mutablePosts.value.associateBy(MomentPost::id)
        val next = transform(mutablePosts.value).map { post ->
            val original = before[post.id]
            if (original != null && (original.comments != post.comments ||
                    original.likedCharacterIds != post.likedCharacterIds ||
                    original.imageDescription != post.imageDescription)) {
                val observed = Instant.now()
                post.copy(lastActivityAt = if (observed.isAfter(original.lastActivityAt))
                    observed else original.lastActivityAt.plusNanos(1))
            } else post
        }.sortedByDescending(MomentPost::createdAt)
        // A displayed post/comment is a durable social action, not a
        // best-effort cache write. An asynchronous apply() can leave memory
        // ahead of disk: a process restart then drops replies that callers
        // were already told succeeded. Persist the entire updated authority
        // before publishing the new StateFlow, and surface write failure.
        val store = checkNotNull(prefs) { "MomentsStore must be initialized before a social action" }
        val existingUnread = store.getStringSet(KEY_UNREAD_CHARACTER_IDS, emptySet()).orEmpty()
        val unread = MomentOwnerUnread.afterMutation(
            before = mutablePosts.value,
            after = next,
            current = existingUnread,
        ) { post -> MomentFriendAccess.canView(post, MomentFriendAccess.OWNER) }
        // Persist timeline truth and owner-facing unread receipt atomically.
        // Publishing the StateFlows before commit could leave a lost red dot after restart.
        check(store.edit()
            .putString(KEY_POSTS, encode(next).toString())
            .putStringSet(KEY_UNREAD_CHARACTER_IDS, unread)
            .commit()) {
            "Failed to durably persist Moments and unread activity before publishing"
        }
        mutablePosts.value = next
        mutableUnreadCharacterPosts.value = unread.size
    }

    private fun encode(values: List<MomentPost>): JSONArray = JSONArray().apply {
        values.forEach { post ->
            put(JSONObject().apply {
                put("id", post.id)
                put("authorType", post.authorType.name)
                put("authorCharacterId", post.authorCharacterId ?: JSONObject.NULL)
                put("content", post.content)
                put("createdAt", post.createdAt.toString())
                put("lastActivityAt", post.lastActivityAt.toString())
                put("imageUri", post.imageUri ?: JSONObject.NULL)
                put("imageDescription", post.imageDescription)
                put("imageUnderstandingStatus", post.imageUnderstandingStatus.name)
                put("imageUnderstandingAttempts", post.imageUnderstandingAttempts)
                put("imageUnderstandingError", post.imageUnderstandingError)
                put("likedCharacterIds", JSONArray(post.likedCharacterIds.toList()))
                put("comments", JSONArray().apply {
                    post.comments.forEach { comment ->
                        put(
                            JSONObject()
                                .put("id", comment.id)
                                .put("characterId", comment.characterId)
                                .put("content", comment.content)
                                .put("createdAt", comment.createdAt.toString())
                                .put("replyToCommentId", comment.replyToCommentId ?: JSONObject.NULL)
                                .put("replyToCharacterId", comment.replyToCharacterId ?: JSONObject.NULL),
                        )
                    }
                })
            })
        }
    }

    private fun decode(raw: String?): List<MomentPost> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val content = item.optString("content").trim()
                    val imageUri = item.optString("imageUri").normalizedMomentImageUri()
                    if (content.isBlank() && imageUri == null) continue
                    val imageDescription = item.optString("imageDescription").trim()
                    val status = runCatching {
                        MomentImageUnderstandingStatus.valueOf(item.optString("imageUnderstandingStatus"))
                    }.getOrElse {
                        initialImageStatus(imageUri, imageDescription)
                    }
                    val likes = item.optJSONArray("likedCharacterIds")?.let { values ->
                        buildSet { for (i in 0 until values.length()) add(values.optString(i)) }
                    }.orEmpty()
                    val comments = item.optJSONArray("comments")?.let { values ->
                        buildList {
                            for (i in 0 until values.length()) {
                                val value = values.optJSONObject(i) ?: continue
                                val text = value.optString("content").trim()
                                if (text.isNotBlank()) add(
                                    MomentComment(
                                        id = value.optString("id").ifBlank { UUID.randomUUID().toString() },
                                        characterId = value.optString("characterId"),
                                        content = text,
                                        createdAt = value.optString("createdAt").toMomentInstantOrNow(),
                                        replyToCommentId = value.optString("replyToCommentId").normalizedMomentNullableString(),
                                        replyToCharacterId = value.optString("replyToCharacterId").normalizedMomentNullableString(),
                                    ),
                                )
                            }
                        }
                    }.orEmpty()
                    add(
                        MomentPost(
                            id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
                            authorType = runCatching { MomentAuthorType.valueOf(item.optString("authorType")) }.getOrDefault(MomentAuthorType.User),
                            authorCharacterId = item.optString("authorCharacterId").normalizedMomentNullableString(),
                            content = content,
                            createdAt = item.optString("createdAt").toMomentInstantOrNow(),
                            lastActivityAt = item.optString("lastActivityAt")
                                .takeIf(String::isNotBlank)?.toMomentInstantOrNow()
                                ?: item.optString("createdAt").toMomentInstantOrNow(),
                            likedCharacterIds = likes,
                            comments = comments,
                            imageUri = imageUri,
                            imageDescription = imageDescription,
                            imageUnderstandingStatus = status,
                            imageUnderstandingAttempts = item.optInt("imageUnderstandingAttempts", 0).coerceIn(0, MAX_IMAGE_UNDERSTANDING_ATTEMPTS),
                            imageUnderstandingError = item.optString("imageUnderstandingError").trim().take(500),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun initialImageStatus(imageUri: String?, imageDescription: String): MomentImageUnderstandingStatus = when {
        imageUri.isNullOrBlank() -> MomentImageUnderstandingStatus.None
        imageDescription.isNotBlank() -> MomentImageUnderstandingStatus.Ready
        else -> MomentImageUnderstandingStatus.Pending
    }
}

private fun String?.normalizedMomentImageUri(): String? = this
    ?.trim()
    ?.takeUnless { value -> value.isBlank() || value.equals("null", ignoreCase = true) }

private fun String?.normalizedMomentNullableString(): String? = this
    ?.trim()
    ?.takeUnless { value -> value.isBlank() || value.equals("null", ignoreCase = true) }

private fun String.toMomentInstantOrNow(): Instant = runCatching { Instant.parse(this) }.getOrDefault(Instant.now())
