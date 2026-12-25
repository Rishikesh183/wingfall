package app.wingfall

import app.wingfall.ControlStep.*

/* Whether a direct step may run, and whether the screen shows that the step before it worked. */

internal enum class Decision { DIRECT, REVIEW, MANUAL, MISSING }

/** Buttons that pay, send, delete, sign in or agree to something. The user always presses these. */
private val consequential = wordsAnywhere(
    listOf(
        // English
        "pay, buy, purchase, order, checkout, subscribe, transfer, send, submit, share, post, publish, call, dial",
        "delete, erase, remove, reset, factory, install, uninstall, unlock, password, log in, sign in, sign up",
        "accept, agree, allow, approve, authorize, confirm, grant, continue, ok, yes",
        // Spanish, French, German, Italian, Portuguese
        "eliminar, borrar, pagar, enviar, comprar", "supprimer, envoyer, payer, acheter",
        "löschen, senden, bezahlen", "elimina, paga, invia", "excluir, apagar",
        // Romanian, Czech, Polish, Finnish, Swedish, Turkish
        "șterge, plătește, trimite", "smazat, odstranit, zaplatit, odeslat", "usuń, zapłać, wyślij",
        "poista, maksa, lähetä", "radera, ta bort, betala, skicka", "sil, öde, gönder",
        // Russian, Ukrainian, Greek
        "удалить, оплатить, отправить", "видалити, сплатити, надіслати", "διαγραφή, πληρωμή, αποστολή",
        // Arabic, Persian, Urdu, Hebrew
        "حذف, دفع, إرسال", "ارسال, پرداخت", "ادائیگی, بھیجیں", "מחק, מחיקה, תשלום, שליחה",
        // Bengali, Hindi, Marathi, Tamil
        "মুছুন, পেমেন্ট, পাঠান", "हटाएं, हटाएँ, भुगतान, भेजें", "हटवा, पैसे द्या, पाठवा", "நீக்கு, பணம் செலுத்து, அனுப்பு",
        // Filipino, Indonesian, Malay, Swahili, Vietnamese, Thai
        "tanggalin, bayaran, ipadala", "hapus, bayar, kirim", "padam, hantar", "futa, lipa, tuma",
        "xóa, thanh toán, gửi", "ลบ, ชำระเงิน, ส่ง"
    ).joinToString(", "),
    // Chinese, Japanese, Korean
    "付款 支付 购买 转账 订阅 下单 发送 发布 提交 分享 拨打 删除 移除 清空 重置 安装 卸载 解锁 登录 确认 同意 允许 授权 " +
        "削除 送信 送る 購入 支払い 許可 결제 구매 전송 삭제 보내기",
    letter = """[\p{L}\p{M}\p{N}]"""
)

internal fun consequentialControl(text: String) = consequential.containsMatchIn(text)

private fun offLimits(label: String) = privateControl(label) || consequentialControl(label)

/** Search boxes and filters only change what is shown. */
internal val searchLabels = setOf(
    "search", "find", "filter", "搜索", "查找", "筛选", "検索", "buscar", "rechercher", "suchen"
)
internal val navigationLabels = searchLabels + listOf("show more", "show less", "expand", "collapse", "展开", "收起")

internal fun ControlScreen.decision(step: ControlStep, model: Boolean, quick: Boolean): Decision {
    val trusted = if (quick && !model) Decision.DIRECT else Decision.REVIEW
    return when (step) {
        Stop, Inspect -> Decision.DIRECT
        // Reading answers the user's own question. A model has no reason to ask for it.
        is ReadRow, is WaitFor -> if (model) Decision.MANUAL else Decision.DIRECT
        is ReadSelection -> Decision.MANUAL // Read separately, so it never needs a screen to act on.
        is Search, is ScrollUntil -> Decision.MISSING // Turned into plain steps before they get here.
        is Open -> if (model && step.destination !is Destination) Decision.MANUAL else trusted
        Home, Recents -> trusted
        Back -> Decision.REVIEW
        else -> resolve(step)?.let { decisionOn(it, step, model, trusted) } ?: Decision.MISSING
    }
}

private fun decisionOn(target: ControlTarget, step: ControlStep, model: Boolean, trusted: Decision): Decision {
    if (step.isPoint) return if (model) Decision.REVIEW else Decision.DIRECT
    // A switch changes a setting, and a caption means the control has no name of its own.
    val harmless = if (target.checked == null && target.caption == null) trusted else Decision.REVIEW
    if (step is Scroll) return harmless
    if (offLimits(target.label)) return Decision.MANUAL
    val name = target.label.lowercase()
    return when (step) {
        is Tap -> if (!step.hold && name in navigationLabels) harmless else Decision.REVIEW
        is Drag -> if (model || offLimits(step.destination)) Decision.MANUAL else Decision.REVIEW
        is Type -> when {
            privateControl(step.text) || model && step.label == null -> Decision.MANUAL
            step.label == null || name !in searchLabels || controlLabel(step.text) == null -> Decision.REVIEW
            else -> harmless
        }
        else -> Decision.REVIEW
    }
}

// ---- Did the last step work?

internal fun ControlScreen.sameApp(other: ControlScreen) =
    windowId == other.windowId && packageName == other.packageName

/** True if [after] shows an effect of [step] itself. A clock that moved on is not enough. */
internal fun ControlScreen.canContinue(step: ControlStep, next: ControlStep, after: ControlScreen): Boolean {
    if (after == this || !sameApp(after)) return false
    when (next) {
        is WaitFor -> return true
        is Search -> return after.searchSteps(next, canOpen = false) != null
        is ReadRow -> return newResult(step, next, after)
        else -> if (resolve(next) == null && after.resolve(next) != null) return true
    }
    val used = resolve(step) ?: return false
    val now = after.targets.singleOrNull { it.node == used.node }
    if (step is Scroll) return now != null && scrolled(used, now, after)
    return now == null || now.checked != used.checked || now.selected != used.selected
}

/** A row counts as a search result only if it was missing before the search was sent. */
private fun ControlScreen.newResult(step: ControlStep, row: ReadRow, after: ControlScreen): Boolean {
    val send = searchButton(opening = false)?.label ?: return false
    return step == Tap(send) && match(WaitFor(row.label)) == LabelMatch.ABSENT && after.readRow(row.label) != null
}

private fun ControlScreen.scrolled(list: ControlTarget, now: ControlTarget, after: ControlScreen): Boolean {
    if (now.scrollActions != list.scrollActions) return true
    fun ControlScreen.rows() = targets.filter { it.node.path.startsWith("${list.node.path}.") }
    val later = after.rows().associateBy { it.node }
    return rows().any { row ->
        val same = later[row.node]
        same == null || Triple(same.left, same.top, same.available) != Triple(row.left, row.top, row.available)
    }
}

// ---- Labels on the screen

internal enum class LabelMatch { ABSENT, FOUND, UNAVAILABLE }

internal fun ControlScreen.match(step: WaitFor): LabelMatch {
    if (step.label != controlLabel(step.label)) return LabelMatch.UNAVAILABLE
    val named = targets.filter { it.label.lowercase() == step.label.lowercase() }
    return when {
        named.isEmpty() -> LabelMatch.ABSENT
        named.size == 1 && named[0].available && !named[0].editor -> LabelMatch.FOUND
        else -> LabelMatch.UNAVAILABLE
    }
}

/** Names a model may choose from: usable, unique and without consequences. */
internal fun ControlScreen.shareableLabels(): List<String> = targets.groupBy { it.label.lowercase() }.values
    .mapNotNull { it.singleOrNull() }
    .filter { target ->
        val usable = target.available && target.actionable && !target.draggable && (target.editable || !target.editor)
        usable && target.caption == null && target.label == controlLabel(target.label) && !consequentialControl(target.label)
    }
    .take(PLANNER_MAX_LABELS).map { it.label }

// ---- A plan in progress

/** Text that was typed and checked. It must still be in its field when later steps run. */
internal class VerifiedEntry(val target: ControlTarget, val text: String)

internal class ControlPlan(steps: List<ControlStep>, val model: Boolean, val quick: Boolean, val started: Long) {
    init {
        require(steps.validSequence(model))
    }

    /** Set when the plan scrolls until a label appears. It is then tried a limited number of times. */
    val until = steps.singleOrNull() as? ScrollUntil
    var steps = if (until == null) steps.toList() else List(MAX_STEPS) { Scroll(until.direction) }
        private set
    var position = 0
        private set
    var entries = emptyList<VerifiedEntry>()
        private set
    private var searchButton: ControlTarget? = null

    val current get() = steps[position]
    val last get() = position + 1 == steps.size

    fun valid(now: Long) = now in started until started + Session.LIFETIME_MS

    fun waitDeadline(now: Long) = (now + LONGEST_WAIT_MS).coerceAtMost(started + Session.LIFETIME_MS)

    fun advance(before: ControlScreen) {
        check(!last)
        (current as? Type)?.let { entries += VerifiedEntry(checkNotNull(before.resolve(it)), it.text) }
        position++
    }

    /** Turns a search into steps for this screen's form. False means the form is missing or changed. */
    fun prepareSearch(screen: ControlScreen): Boolean {
        val step = current
        if (step is Tap && searchButton != null) return formUnchanged(screen)
        if (step !is Search) return true
        val form = screen.searchSteps(step, canOpen = position == 0) ?: return false
        val send = form.last()
        if (send is Tap) searchButton = screen.resolve(send) ?: return false
        steps = steps.subList(0, position) + form + steps.subList(position + 1, steps.size)
        return true
    }

    /** Suggestions can put a different "Find" where the form's button was. */
    private fun formUnchanged(screen: ControlScreen): Boolean {
        val typed = entries.singleOrNull()?.target?.node ?: return false
        if (screen.targets.singleOrNull { it.editor }?.node != typed) return false
        if (screen.searchButton(opening = false) != searchButton) return false
        val result = steps.getOrNull(position + 1) as? ReadRow ?: return true
        return screen.match(WaitFor(result.label)) == LabelMatch.ABSENT
    }

    private companion object {
        const val LONGEST_WAIT_MS = 5_000L
    }
}
