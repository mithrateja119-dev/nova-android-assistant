package com.skyagent.nativeactions

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.skyagent.accessibility.AccessibilityCommandBus
import com.skyagent.accessibility.RawUiNode
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.UiElement
import com.skyagent.agent.ActionResult
import com.skyagent.agent.AgentAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Call direction observed strictly from the visible Phone Recents UI (never inferred).
 */
enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED,
    DECLINED,
    UNKNOWN
}

/**
 * Outcome of reading the latest visible recent-call entry via AccessibilityService.
 */
sealed class PhoneRecentsOutcome {
    data class LatestEntry(
        val displayName: String,
        val direction: CallDirection,
        val message: String
    ) : PhoneRecentsOutcome()

    data class NameUnavailable(
        val direction: CallDirection = CallDirection.UNKNOWN,
        val message: String
    ) : PhoneRecentsOutcome()

    data class Unavailable(val message: String) : PhoneRecentsOutcome()
    data object Cancelled : PhoneRecentsOutcome()
}

/**
 * Internal extraction verdict for the topmost visible row on a Phone Recents screen.
 */
sealed class LatestEntryParse {
    data class Entry(
        val displayName: String,
        val direction: CallDirection = CallDirection.UNKNOWN
    ) : LatestEntryParse()

    data class NumberOnlyOrMissing(
        val direction: CallDirection = CallDirection.UNKNOWN
    ) : LatestEntryParse()

    data class Ambiguous(
        val direction: CallDirection = CallDirection.UNKNOWN,
        val candidateCount: Int
    ) : LatestEntryParse()

    data object NotRecentsScreen : LatestEntryParse()
}

/**
 * Narrowly scoped, privacy-hardened helper for reading ONLY the latest visible recent-call
 * entry from the device's verified default Phone application (H5 + H5.1).
 *
 * Security & privacy invariants:
 * - Zero `READ_CALL_LOG` or `READ_CONTACTS` permissions.
 * - Zero `CallLog` or `Contacts` content-provider queries.
 * - Zero OCR, zero screenshots, zero Cloud upload.
 * - Zero logging of caller names, phone numbers, or private call details.
 * - Inspects the unpruned local `RawUiNode` row hierarchy (avoiding `TreePruner`'s 40-element
 *   cap which can drop non-clickable `text_call_log_main` caller-name `TextView`s).
 * - Never taps call, dial, edit, delete, or unrelated controls.
 * - Never guesses a name from a phone number or from multiple ambiguous text nodes.
 * - Distinguishes incoming, outgoing, missed, and declined calls when the UI exposes direction.
 */
object PhoneRecentsHelper {

    const val MESSAGE_NAME_UNAVAILABLE =
        "I can see the latest visible recent-call entry, but its contact name isn't available."
    const val MESSAGE_NAME_AMBIGUOUS =
        "I can see the latest visible recent-call entry, but its contact name isn't clearly exposed."

    private const val SETTLE_AFTER_LAUNCH_MS = 1_100L
    private const val SETTLE_AFTER_TAB_MS = 900L

    private val NON_NAME_LABELS = setOf(
        "recents", "recent", "recent calls", "call history", "calls",
        "keypad", "contacts", "favorites", "favourites", "voicemail", "places",
        "search", "more options", "filter", "menu", "settings", "back", "navigate up",
        "today", "yesterday", "earlier", "older", "this week", "last week",
        "missed", "incoming", "outgoing", "declined", "cancelled", "canceled",
        "rejected", "blocked", "spam", "answered", "unanswered", "missed call",
        "incoming call", "outgoing call", "declined call", "rejected call",
        "video call", "voice call", "hd", "call", "message", "info", "details",
        "history", "delete", "edit", "sim 1", "sim 2", "sim1", "sim2",
        "mobile", "home", "work", "other", "phone", "dialer",
        "all calls", "all", "missed calls", "create contact",
        "add to contacts", "add to existing contact", "send message", "video"
    )

    private val TIME_OR_DURATION_REGEX = Regex(
        """^(?:\d{1,2}:\d{2}(?:\s*[ap]m)?|\d+\s*(?:min|mins|minute|minutes|hr|hrs|hour|hours|sec|secs|second|seconds|day|days)(?:\s+ago)?|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)\b.*|(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)\s+\d{1,2}\b.*|just\s+now|now)$""",
        RegexOption.IGNORE_CASE
    )
    private val CALL_COUNT_REGEX = Regex("""^\(\d+\)$""")
    private val FORBIDDEN_TAB_WORDS = Regex("""\b(?:call|dial|keypad|contacts|delete|edit|block|settings|voicemail|favorites|favourites|more)\b""", RegexOption.IGNORE_CASE)
    private val RECENTS_TAB_WORDS = Regex("""^(?:recents?|call\s+history|calls)$""", RegexOption.IGNORE_CASE)
    private val PHONE_NUMBER_CHARS = Regex("""^[+\d\s\-()./*#]+$""")
    private val HAS_LETTER = Regex("""\p{L}""")

    // Verified Samsung One UI + generic AOSP Recents resource ID tails.
    private val LIST_RESOURCE_IDS = setOf(
        "recycler_view_call_log", "call_log_list", "recent_list",
        "recents_list", "history_list", "call_history", "logs_list"
    )
    private val PRIMARY_NAME_RESOURCE_IDS = setOf(
        "text_call_log_main", "primary_action_view", "caller_name", "name", "contact_name", "title"
    )
    private val SUB_HEADER_RESOURCE_IDS = setOf(
        "container_call_log_sub_header", "text_call_log_header", "section_header", "date_header"
    )
    private val TYPE_ICON_RESOURCE_IDS = setOf(
        "image_call_log_type_icon", "call_type_icon", "call_type_icons", "call_direction_icon"
    )
    private val METADATA_RESOURCE_IDS = setOf(
        "text_call_log_time", "text_call_log_sub", "text_call_log_count", "text_call_log_duration",
        "continer_call_log_time_extra", "container_call_log_time_extra", "call_log_time", "date", "duration"
    )

    fun resolveDefaultDialerPackage(context: Context): String? {
        val roleManager = context.getSystemService(RoleManager::class.java)
        val rolePkg = runCatching {
            roleManager?.let { rm ->
                if (rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                    context.packageManager
                        .resolveActivity(Intent(Intent.ACTION_DIAL), PackageManager.MATCH_DEFAULT_ONLY)
                        ?.activityInfo?.packageName
                } else null
            }
        }.getOrNull()

        val resolved = rolePkg ?: runCatching {
            context.packageManager
                .resolveActivity(Intent(Intent.ACTION_DIAL), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()

        return resolved?.trim()?.takeIf { pkg ->
            pkg.isNotEmpty() && pkg != "android" && pkg != "com.android.intentresolver"
        }
    }

    fun findRecentsTabElement(screen: ScreenState): UiElement? =
        screen.elements.firstOrNull { el ->
            if (!el.clickable || !el.enabled || !el.bounds.isValid) return@firstOrNull false
            val text = el.text?.trim().orEmpty()
            val desc = el.contentDescription?.trim().orEmpty()
            val shortRes = resTail(el.resourceId)
            val combined = "$text $desc".trim()

            if (FORBIDDEN_TAB_WORDS.containsMatchIn(combined) &&
                !RECENTS_TAB_WORDS.matches(text) &&
                !RECENTS_TAB_WORDS.matches(desc)
            ) {
                return@firstOrNull false
            }

            val matchesLabel = RECENTS_TAB_WORDS.matches(text) ||
                RECENTS_TAB_WORDS.matches(desc) ||
                (desc.startsWith("Recents", ignoreCase = true) && desc.contains("tab", ignoreCase = true))
            val matchesResId = shortRes.contains("recents_tab") ||
                shortRes.contains("tab_recents") ||
                shortRes == "recents" ||
                shortRes == "log_tab"
            matchesLabel || matchesResId
        }

    fun isPhoneNumberOnly(rawText: String): Boolean {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) return false
        if (HAS_LETTER.containsMatchIn(cleaned)) return false
        return cleaned.count { it.isDigit() } >= 3 && PHONE_NUMBER_CHARS.matches(cleaned)
    }

    fun isLikelyRecentsRawTree(root: RawUiNode): Boolean =
        findRecentsListNode(root) != null

    /**
     * Structural extractor over the unpruned [RawUiNode] tree (H5.1).
     * Walks the real Recents `RecyclerView`/`ListView`, skips date sub-headers, selects
     * strictly the FIRST visible call-log row, reads its direction + primary name, and
     * refuses to guess when multiple distinct text candidates are present.
     */
    fun extractLatestEntryFromRawTree(root: RawUiNode): LatestEntryParse {
        val listNode = findRecentsListNode(root) ?: return LatestEntryParse.NotRecentsScreen

        val orderedRows = listNode.children
            .filter { it.isVisible && it.bounds.isValid }
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))

        val firstCallRow = orderedRows.firstOrNull { row ->
            !isSubHeaderRow(row) && hasCallRowSignal(row)
        } ?: return LatestEntryParse.NumberOnlyOrMissing(CallDirection.UNKNOWN)

        val descendants = mutableListOf<RawUiNode>()
        collectDescendants(firstCallRow, descendants)

        val direction = detectCallDirection(descendants)

        // 1. Prefer explicit primary-name resource ID inside this single row (e.g., Samsung text_call_log_main).
        val primaryMatches = descendants
            .filter { resTail(it.resourceId) in PRIMARY_NAME_RESOURCE_IDS }
            .mapNotNull { cleanCandidateText(it.text) }
            .distinct()

        if (primaryMatches.size == 1) {
            val value = primaryMatches.first()
            return if (isPhoneNumberOnly(value)) {
                LatestEntryParse.NumberOnlyOrMissing(direction)
            } else {
                LatestEntryParse.Entry(value, direction)
            }
        }
        if (primaryMatches.size > 1) {
            return LatestEntryParse.Ambiguous(direction, primaryMatches.size)
        }

        // 2. Fallback structural scan inside this single row (excluding timestamps, durations, types, buttons).
        val fallbackCandidates = descendants
            .filter { !it.isPassword && !it.isEditable && !it.isClickable }
            .filter { resTail(it.resourceId) !in METADATA_RESOURCE_IDS }
            .filter { resTail(it.resourceId) !in TYPE_ICON_RESOURCE_IDS }
            .mapNotNull { cleanCandidateText(it.text) }
            .distinct()

        return when {
            fallbackCandidates.isEmpty() -> LatestEntryParse.NumberOnlyOrMissing(direction)
            fallbackCandidates.size == 1 -> {
                val only = fallbackCandidates.first()
                if (isPhoneNumberOnly(only)) {
                    LatestEntryParse.NumberOnlyOrMissing(direction)
                } else {
                    LatestEntryParse.Entry(only, direction)
                }
            }
            // Do NOT guess when multiple distinct text nodes could be the name!
            else -> LatestEntryParse.Ambiguous(direction, fallbackCandidates.size)
        }
    }

    /**
     * Formats an honest, direction-aware user message.
     * Never calls an outgoing call "the latest caller".
     */
    fun formatEntryMessage(name: String, direction: CallDirection): String = when (direction) {
        CallDirection.INCOMING -> "Your latest incoming call was from $name."
        CallDirection.MISSED -> "Your latest missed call was from $name."
        CallDirection.OUTGOING -> "Your latest visible recent-call entry is an outgoing call to $name."
        CallDirection.DECLINED -> "Your latest visible recent-call entry is a declined call from $name."
        CallDirection.UNKNOWN -> "Your latest visible recent-call entry is $name."
    }

    fun formatUnavailableMessage(direction: CallDirection): String = when (direction) {
        CallDirection.OUTGOING -> "Your latest visible recent-call entry is an outgoing call, but its contact name isn't available."
        CallDirection.INCOMING -> "Your latest incoming call is visible, but its contact name isn't available."
        CallDirection.MISSED -> "Your latest missed call is visible, but its contact name isn't available."
        CallDirection.DECLINED -> "Your latest visible recent-call entry is a declined call, but its contact name isn't available."
        CallDirection.UNKNOWN -> MESSAGE_NAME_UNAVAILABLE
    }

    /**
     * Privacy-safe summary of the parsed outcome (contains NO names or phone numbers).
     */
    fun privacySafeSummary(parse: LatestEntryParse): String = when (parse) {
        is LatestEntryParse.Entry -> "status=NAME dir=${parse.direction.name}"
        is LatestEntryParse.NumberOnlyOrMissing -> "status=NUMBER_ONLY_OR_MISSING dir=${parse.direction.name}"
        is LatestEntryParse.Ambiguous -> "status=AMBIGUOUS dir=${parse.direction.name} candidates=${parse.candidateCount}"
        LatestEntryParse.NotRecentsScreen -> "status=NOT_RECENTS_SCREEN"
    }

    suspend fun readLatestCaller(
        context: Context,
        onStatusUpdate: (String) -> Unit = {},
        diagnosticLogger: (String) -> Unit = {}
    ): PhoneRecentsOutcome {
        val defaultPkg = resolveDefaultDialerPackage(context)
            ?: return PhoneRecentsOutcome.Unavailable("The default Phone application could not be identified on this device.")

        if (!AccessibilityCommandBus.isServiceAvailable()) {
            return PhoneRecentsOutcome.Unavailable("Enable Nova Accessibility Service in Android Settings to read the latest visible recent-call entry.")
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(defaultPkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return PhoneRecentsOutcome.Unavailable("The default Phone application ($defaultPkg) is unavailable.")

        return try {
            onStatusUpdate("Opening Phone...")
            diagnosticLogger("[Native] Phone Recents: launching default dialer ($defaultPkg).")
            context.startActivity(launchIntent)
            delay(SETTLE_AFTER_LAUNCH_MS)

            onStatusUpdate("Checking Recents screen...")
            var rawPair = AccessibilityCommandBus.captureRawTree()
            if (rawPair == null || rawPair.first != defaultPkg) {
                delay(500L)
                rawPair = AccessibilityCommandBus.captureRawTree()
            }

            val needsNavigation = rawPair == null ||
                rawPair.first != defaultPkg ||
                !isLikelyRecentsRawTree(rawPair.second)

            if (needsNavigation) {
                val snap = AccessibilityCommandBus.captureSnapshot()
                    ?: return PhoneRecentsOutcome.Unavailable("Unable to observe the Phone screen.")
                if (snap.packageName != defaultPkg) {
                    return PhoneRecentsOutcome.Unavailable("The default Phone application did not appear in the foreground.")
                }
                val recentsTab = findRecentsTabElement(snap)
                    ?: return PhoneRecentsOutcome.Unavailable("Could not find the Recents tab in the Phone app.")
                onStatusUpdate("Opening Recents...")
                diagnosticLogger("[Native] Phone Recents: navigating to Recents tab.")
                val tapRes = AccessibilityCommandBus.executeAction(
                    AgentAction.Tap(snapshotId = snap.snapshotId, elementId = recentsTab.id)
                )
                if (tapRes !is ActionResult.Success) {
                    return PhoneRecentsOutcome.Unavailable("Unable to open the Recents tab safely.")
                }
                delay(SETTLE_AFTER_TAB_MS)
                rawPair = AccessibilityCommandBus.captureRawTree()
            }

            if (rawPair == null || rawPair.first != defaultPkg) {
                return PhoneRecentsOutcome.Unavailable("Unable to observe the Phone Recents screen.")
            }

            onStatusUpdate("Reading latest visible recent-call entry...")
            val parsed = extractLatestEntryFromRawTree(rawPair.second)
            // Strictly privacy-safe log: status & direction enum ONLY — never names or numbers!
            diagnosticLogger("[Native] Phone Recents: ${privacySafeSummary(parsed)}")

            when (parsed) {
                is LatestEntryParse.Entry -> PhoneRecentsOutcome.LatestEntry(
                    displayName = parsed.displayName,
                    direction = parsed.direction,
                    message = formatEntryMessage(parsed.displayName, parsed.direction)
                )
                is LatestEntryParse.NumberOnlyOrMissing -> PhoneRecentsOutcome.NameUnavailable(
                    direction = parsed.direction,
                    message = formatUnavailableMessage(parsed.direction)
                )
                is LatestEntryParse.Ambiguous -> PhoneRecentsOutcome.NameUnavailable(
                    direction = parsed.direction,
                    message = MESSAGE_NAME_AMBIGUOUS
                )
                LatestEntryParse.NotRecentsScreen ->
                    PhoneRecentsOutcome.Unavailable("Could not confirm the Phone Recents list is visible.")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            PhoneRecentsOutcome.Unavailable("Unable to open the Phone application safely.")
        }
    }

    private fun findRecentsListNode(root: RawUiNode): RawUiNode? {
        val stack = ArrayDeque<RawUiNode>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            if (!node.isVisible) continue
            val shortRes = resTail(node.resourceId)
            val simpleCls = node.className?.substringAfterLast('.').orEmpty()
            val isListClass = simpleCls == "RecyclerView" || simpleCls == "ListView"
            val hasCallItemChild = node.children.any { resTail(it.resourceId) == "item_call_log" }
            if (isListClass && (shortRes in LIST_RESOURCE_IDS || hasCallItemChild)) {
                return node
            }
            for (child in node.children) stack.addLast(child)
        }
        return null
    }

    private fun isSubHeaderRow(row: RawUiNode): Boolean {
        val shortRes = resTail(row.resourceId)
        if (shortRes in SUB_HEADER_RESOURCE_IDS) return true
        if (row.children.any { resTail(it.resourceId) in SUB_HEADER_RESOURCE_IDS }) return true
        val desc = mutableListOf<RawUiNode>()
        collectDescendants(row, desc)
        val texts = desc.mapNotNull { it.text?.trim()?.lowercase()?.takeIf { t -> t.isNotEmpty() } }
        return texts.size == 1 && texts.single() in setOf("today", "yesterday", "earlier", "older", "this week", "last week")
    }

    private fun hasCallRowSignal(row: RawUiNode): Boolean {
        if (resTail(row.resourceId) == "item_call_log") return true
        val desc = mutableListOf<RawUiNode>()
        collectDescendants(row, desc)
        return desc.any {
            val r = resTail(it.resourceId)
            r in PRIMARY_NAME_RESOURCE_IDS || r in TYPE_ICON_RESOURCE_IDS || !it.text.isNullOrBlank()
        }
    }

    private fun detectCallDirection(descendants: List<RawUiNode>): CallDirection {
        // Prioritize explicit call-type icon contentDescription (e.g., Samsung image_call_log_type_icon).
        val iconDescs = descendants
            .filter { resTail(it.resourceId) in TYPE_ICON_RESOURCE_IDS }
            .mapNotNull { it.contentDescription?.trim()?.lowercase() }
        for (d in iconDescs) {
            parseDirectionKeyword(d)?.let { return it }
        }
        // Fallback: inspect other descendant descriptions/labels inside this single row.
        for (node in descendants) {
            parseDirectionKeyword(node.contentDescription?.lowercase().orEmpty())?.let { return it }
            parseDirectionKeyword(node.text?.lowercase().orEmpty())?.let { return it }
        }
        return CallDirection.UNKNOWN
    }

    private fun parseDirectionKeyword(lower: String): CallDirection? = when {
        lower.contains("missed") -> CallDirection.MISSED
        lower.contains("outgoing") || lower.contains("dialed") || lower.contains("dialled") -> CallDirection.OUTGOING
        lower.contains("declined") || lower.contains("rejected") -> CallDirection.DECLINED
        lower.contains("incoming") || lower.contains("received") -> CallDirection.INCOMING
        else -> null
    }

    private fun cleanCandidateText(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = trimmed.lowercase()
        if (lower in NON_NAME_LABELS) return null
        if (TIME_OR_DURATION_REGEX.matches(trimmed)) return null
        if (CALL_COUNT_REGEX.matches(trimmed)) return null
        val stripped = trimmed.replace(Regex("""\s*\(\d+\)\s*$"""), "").trim()
        if (stripped.isEmpty() || stripped.lowercase() in NON_NAME_LABELS) return null
        return stripped
    }

    private fun collectDescendants(node: RawUiNode, out: MutableList<RawUiNode>) {
        out.add(node)
        for (child in node.children) {
            if (child.isVisible) collectDescendants(child, out)
        }
    }

    private fun resTail(resourceId: String?): String =
        resourceId?.substringAfterLast('/')?.lowercase().orEmpty()
}
