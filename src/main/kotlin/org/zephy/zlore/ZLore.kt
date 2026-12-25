package org.zephy.zlore

import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.event.Event
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.ComponentSerialization
import net.minecraft.resources.Identifier
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.item.component.ItemLore
import org.zephy.zcore.ItemUtils
import org.zephy.zcore.TextComponent
import org.zephy.zcore.TextUtils
import org.zephy.zcore.ZCore
import org.zephy.zrenderlib.RenderUtils
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.regex.Matcher
import kotlin.random.Random

object ZLore : ClientModInitializer {
    const val MOD_ID = "zlore"
    private const val LORE_ACTIONS_KEY = "loreActions"
    private const val MAX_SPLIT_WIDTH = 512

    private val LATE_PHASE: Identifier = Identifier.fromNamespaceAndPath(MOD_ID, "late")
    private val lock = Any()

    @JvmStatic
    var isDebug = false

    private val ADDITIVE_ACTIONS = setOf("insert", "append")

    private val ACTION_ORDER = mapOf(
        "remove" to 0,
        "replaceLine" to 1,
        "insert" to 2,
    )

    private class LoreAction(
        val moduleName: String,
        val action: String,
        val lineIndex: Int,
        val newContent: Any?,
        val contentToReplace: String,
        val priority: Int,
        val content: String = TextUtils.joinFormatted(newContent, "\n"),
    ) {
        val key = "$moduleName:$action:$lineIndex:${if (action in ADDITIVE_ACTIONS) content else ""}:$contentToReplace:$priority"
        val lines: List<Component> by lazy { toLines(newContent) }

        fun toTag() = CompoundTag().apply {
            putInt("session", session)
            putString("moduleName", moduleName)
            putString("action", action)
            putInt("lineIndex", lineIndex)
            putString("newContent", content)
            when (newContent) {
                is Component -> store("newComponent", ComponentSerialization.CODEC, toPlainComponent(newContent))
                is Array<*>, is Iterable<*> -> store(
                    "newComponents",
                    COMPONENT_LIST_CODEC,
                    TextUtils.toComponentList(newContent).map(::toPlainComponent),
                )
            }
            putString("contentToReplace", contentToReplace)
            putInt("priority", priority)
        }

        companion object {
            private val COMPONENT_LIST_CODEC = ComponentSerialization.CODEC.listOf()

            fun fromTag(tag: CompoundTag): LoreAction? {
                if (!isCurrentSession(tag)) return null
                val content = tag.getString("newContent").orElse(null) ?: return null
                return LoreAction(
                    moduleName = tag.getString("moduleName").orElse(null) ?: return null,
                    action = tag.getString("action").orElse(null) ?: return null,
                    lineIndex = tag.getInt("lineIndex").orElse(null) ?: return null,
                    newContent = tag.read("newComponent", ComponentSerialization.CODEC).orElse(null)
                        ?: tag.read("newComponents", COMPONENT_LIST_CODEC).orElse(null)
                        ?: content,
                    contentToReplace = tag.getString("contentToReplace").orElse(null) ?: return null,
                    priority = tag.getInt("priority").orElse(null) ?: return null,
                    content = content,
                )
            }

            private fun toPlainComponent(component: Component): Component = Component.empty().apply {
                TextUtils.toTextComponent(component).siblings.forEach { part ->
                    val style = part.style.withClickEvent(null).withHoverEvent(null)
                    append(Component.literal(part.string).setStyle(style))
                }
            }
        }
    }

    private val actionComparator = Comparator<LoreAction> { a, b ->
        if (a.priority != b.priority) return@Comparator a.priority.compareTo(b.priority)
        if (a.moduleName != b.moduleName) return@Comparator a.moduleName.compareTo(b.moduleName)
        if (a.lineIndex != b.lineIndex) {
            if (a.lineIndex == -1) return@Comparator 1
            if (b.lineIndex == -1) return@Comparator -1
            return@Comparator b.lineIndex.compareTo(a.lineIndex)
        }
        (ACTION_ORDER[a.action] ?: 99).compareTo(ACTION_ORDER[b.action] ?: 99)
    }

    private class Stamp(val version: Int, val customData: CustomData?, val actions: List<LoreAction>)

    private val registeredLoreChanges = HashMap<String, HashMap<String, LinkedHashMap<String, LoreAction>>>()
    private var actionsVersion = 0
    private var session = Random.nextInt()
    private val stamps = WeakHashMap<ItemStack, Stamp>()

    override fun onInitializeClient() {
        ItemTooltipCallback.EVENT.addPhaseOrdering(Event.DEFAULT_PHASE, LATE_PHASE)
        ItemTooltipCallback.EVENT.register(LATE_PHASE) { itemStack, _, _, lines ->
            onTooltip(itemStack, lines)
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            unload()
        }
    }

    @JvmStatic
    @JvmOverloads
    fun insert(item: Any?, moduleName: String, lineIndex: Int, newContent: Any?, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "insert", lineIndex, newContent, "", priority))

    @JvmStatic
    @JvmOverloads
    fun append(item: Any?, moduleName: String, newContent: Any?, safeMode: Boolean = true, priority: Int = 0) =
        appendAfterModified(item, moduleName, newContent, safeMode, priority)

    @JvmStatic
    @JvmOverloads
    fun appendAfterModified(item: Any?, moduleName: String, newContent: Any?, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "append", -1, newContent, "", priority))

    @JvmStatic
    @JvmOverloads
    fun appendAfterUnmodified(item: Any?, moduleName: String, newContent: Any?, safeMode: Boolean = true, priority: Int = 0): Boolean {
        return try {
            val insertIndex = getLore(item).size + 1 - (if (safeMode) 0 else 1)
            insert(item, moduleName, insertIndex, newContent, safeMode, priority)
        } catch (e: Exception) {
            ZCore.debug(isDebug, "ZLore:AppendAfterUnmodified", "Error", e)
            false
        }
    }

    @JvmStatic
    @JvmOverloads
    fun remove(item: Any?, moduleName: String, lineIndex: Int, safeMode: Boolean = true, priority: Int = 0) =
        removeLine(item, moduleName, lineIndex, safeMode, priority)

    @JvmStatic
    @JvmOverloads
    fun removeLine(item: Any?, moduleName: String, lineIndex: Int, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "remove", lineIndex, "", "", priority))

    @JvmStatic
    @JvmOverloads
    fun removeLineContent(item: Any?, moduleName: String, contentToRemove: String, formatted: Boolean, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "removeContent" + suffix(formatted), -1, "", contentToRemove, priority))

    @JvmStatic
    @JvmOverloads
    fun removeLineContentRegex(item: Any?, moduleName: String, regexString: String, formatted: Boolean, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "removeContentRegex" + suffix(formatted), -1, "", regexString, priority))

    @JvmStatic
    @JvmOverloads
    fun removeAndInsertRegex(item: Any?, moduleName: String, regexString: String, lineIndex: Int, newContent: Any?, formatted: Boolean, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "removeAndInsertRegex" + suffix(formatted), lineIndex, newContent, regexString, priority))

    @JvmStatic
    @JvmOverloads
    fun replace(item: Any?, moduleName: String, lineIndex: Int, newContent: Any?, safeMode: Boolean = true, priority: Int = 0) =
        replaceLine(item, moduleName, lineIndex, newContent, safeMode, priority)

    @JvmStatic
    @JvmOverloads
    fun replaceLine(item: Any?, moduleName: String, lineIndex: Int, newContent: Any?, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "replaceLine", lineIndex, newContent, "", priority))

    @JvmStatic
    @JvmOverloads
    fun replaceLineContent(item: Any?, moduleName: String, contentToReplace: String, newContent: Any?, formatted: Boolean, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "replaceContent" + suffix(formatted), -1, newContent, contentToReplace, priority))

    @JvmStatic
    @JvmOverloads
    fun replaceLineContentRegex(item: Any?, moduleName: String, regexString: String, newContent: Any?, formatted: Boolean, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "replaceContentRegex" + suffix(formatted), -1, newContent, regexString, priority))

    @JvmStatic
    @JvmOverloads
    fun replaceWord(item: Any?, moduleName: String, contentToReplace: String, newContent: Any?, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "replaceWord", -1, newContent, contentToReplace, priority))

    @JvmStatic
    @JvmOverloads
    fun replaceOrInsertRegex(item: Any?, moduleName: String, regexString: String, lineIndex: Int, newContent: Any?, formatted: Boolean, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "replaceOrInsertRegex" + suffix(formatted), lineIndex, newContent, regexString, priority))

    @JvmStatic
    @JvmOverloads
    fun setLore(item: Any?, moduleName: String, newContentList: Any?, safeMode: Boolean = true, priority: Int = 0) =
        change(item, safeMode, LoreAction(moduleName, "setLore", -1, newContentList, "", priority))

    @JvmStatic
    fun getLoreComponent(itemStack: ItemStack): ItemLore? = itemStack.get(DataComponents.LORE)

    @JvmStatic
    fun getLore(item: Any?): List<TextComponent> = ItemUtils.getItemStackLore(item)

    @JvmStatic
    @JvmOverloads
    fun getProcessedLore(item: Any?, formatted: Boolean = true): List<String> =
        getLore(item).map { processedText(it, formatted) }

    @JvmStatic
    fun clearAllLoreChanges() = synchronized(lock) {
        registeredLoreChanges.clear()
        stripLoreActionsFromOpenContainer(null)
        bump()
    }

    @JvmStatic
    fun clearModuleLoreChanges(moduleName: String) = synchronized(lock) {
        registeredLoreChanges.values.forEach { it.remove(moduleName) }
        stripLoreActionsFromOpenContainer(moduleName)
        bump()
    }

    @JvmStatic
    fun clearAllItemLoreChanges(item: Any?) = synchronized(lock) {
        val itemStack = ItemUtils.getItemStack(item) ?: return@synchronized
        ItemUtils.getSkyblockItemUUID(itemStack)?.let(registeredLoreChanges::remove)
        stripLoreActionsFromStack(itemStack, null)
        bump()
    }

    @JvmStatic
    fun clearModuleItemLoreChanges(moduleName: String, item: Any?) = synchronized(lock) {
        val itemStack = ItemUtils.getItemStack(item) ?: return@synchronized
        ItemUtils.getSkyblockItemUUID(itemStack)?.let { registeredLoreChanges[it]?.remove(moduleName) }
        stripLoreActionsFromStack(itemStack, moduleName)
        bump()
    }

    @JvmStatic
    fun unload() = synchronized(lock) {
        registeredLoreChanges.clear()
        session = Random.nextInt()
        bump()
    }


    private fun isCurrentSession(tag: CompoundTag) = tag.getInt("session").orElse(null) == session

    private fun suffix(formatted: Boolean) = if (formatted) "" else "U"

    private fun bump() {
        actionsVersion++
        stamps.clear()
    }

    private fun change(item: Any?, safeMode: Boolean, action: LoreAction): Boolean {
        val itemStack = ItemUtils.getItemStack(item) ?: throw IllegalArgumentException("Invalid actionData: missing required fields")

        if (safeMode) {
            synchronized(lock) { registerLoreAction(itemStack, action) }
            return true
        }

        return try {
            val lore = itemStack.get(DataComponents.LORE)?.lines()?.toMutableList() ?: mutableListOf()
            applyAction(lore, action, fromTooltip = false, addedLines = newIdentitySet())
            itemStack.set(DataComponents.LORE, ItemLore(lore))
            true
        } catch (e: Exception) {
            ZCore.debug(isDebug, "ZLore:" + action.action, "Error", e)
            false
        }
    }

    private fun registerLoreAction(itemStack: ItemStack, action: LoreAction) {
        if (ZCore.isOnHypixel()) {
            val skyblockUUID = ItemUtils.getSkyblockItemUUID(itemStack)
            if (skyblockUUID != null) {
                val moduleActions = registeredLoreChanges
                    .getOrPut(skyblockUUID) { HashMap() }
                    .getOrPut(action.moduleName) { LinkedHashMap() }
                if (moduleActions[action.key]?.content == action.content) return
                moduleActions[action.key] = action
                bump()
            }
        }

        val root = ItemUtils.getCustomData(itemStack)
        val store = root.getCompound(LORE_ACTIONS_KEY).orElse(null) ?: CompoundTag()
        val stored = store.getCompound(action.key).orElse(null)
        if (stored != null && isCurrentSession(stored) && stored.getString("newContent").orElse(null) == action.content) return

        store.put(action.key, action.toTag())
        root.put(LORE_ACTIONS_KEY, store)
        ItemUtils.setCustomData(itemStack, root)
        bump()
    }

    private fun loadLoreActions(itemStack: ItemStack): LinkedHashMap<String, LoreAction> {
        val actions = LinkedHashMap<String, LoreAction>()
        val store = ItemUtils.getCustomData(itemStack).getCompound(LORE_ACTIONS_KEY).orElse(null) ?: return actions
        for (key in store.keySet()) {
            val tag = store.getCompound(key).orElse(null) ?: continue
            LoreAction.fromTag(tag)?.let { actions[key] = it }
        }
        return actions
    }

    private fun resolveActions(itemStack: ItemStack): List<LoreAction> {
        val customData = itemStack.get(DataComponents.CUSTOM_DATA)
        stamps[itemStack]?.let { stamp ->
            if (stamp.version == actionsVersion && stamp.customData === customData) return stamp.actions
        }

        var actions: Collection<LoreAction>? = null
        if (ZCore.isOnHypixel()) {
            val skyblockUUID = ItemUtils.getSkyblockItemUUID(itemStack)
            if (skyblockUUID != null) {
                val registered = registeredLoreChanges[skyblockUUID]
                actions = if (registered != null) {
                    registered.values.flatMap { it.values }
                } else {
                    loadLoreActions(itemStack).values.also { loaded ->
                        if (loaded.isNotEmpty()) {
                            val byModule = HashMap<String, LinkedHashMap<String, LoreAction>>()
                            loaded.forEach { byModule.getOrPut(it.moduleName) { LinkedHashMap() }[it.key] = it }
                            registeredLoreChanges[skyblockUUID] = byModule
                        }
                    }
                }
            }
        }

        val sorted = (actions ?: loadLoreActions(itemStack).values).sortedWith(actionComparator)
        stamps[itemStack] = Stamp(actionsVersion, customData, sorted)
        return sorted
    }

    private fun onTooltip(itemStack: ItemStack, tooltip: MutableList<Component>) {
        if (!ZCore.isRenderThread()) return
        try {
            synchronized(lock) { applyLoreActions(itemStack, tooltip) }
        } catch (e: Exception) {
            ZCore.debug(isDebug, "ZLore:Tooltip", "Error", e)
        }
    }

    private fun applyLoreActions(itemStack: ItemStack, tooltip: MutableList<Component>) {
        val actions = resolveActions(itemStack)
        if (actions.isEmpty()) return

        val addedLines = newIdentitySet()
        for (action in actions) {
            try {
                if (action.action == "setLore") {
                    applyAction(tooltip, action, fromTooltip = true, addedLines = addedLines)
                    continue
                }
                val before = newIdentitySet().apply { addAll(tooltip) }
                applyAction(tooltip, action, fromTooltip = true, addedLines = addedLines)
                tooltip.filterTo(addedLines) { it !in before }
            } catch (e: Exception) {
                ZCore.debug(isDebug, "ZLore:" + action.action, "Error applying ${action.key}", e)
            }
        }
    }

    private fun toLines(content: Any?): List<TextComponent> {
        if (content !is Component) return TextUtils.toComponentList(content)
        val wrapped = Component.empty().append(content)
        return RenderUtils.splitText(wrapped, MAX_SPLIT_WIDTH).lines.map(TextUtils::toTextComponent)
    }

    private fun processedText(line: Component, formatted: Boolean): String = TextUtils.getText(line, formatted).trim()

    private fun newIdentitySet(): MutableSet<Component> = Collections.newSetFromMap(IdentityHashMap())


    private fun applyAction(lines: MutableList<Component>, action: LoreAction, fromTooltip: Boolean, addedLines: MutableSet<Component>) {
        val target = action.contentToReplace
        val newLines = action.lines
        when (action.action) {
            "insert" -> insertAt(lines, action.lineIndex, newLines)
            "append" -> lines.addAll(newLines)
            "remove" -> if (action.lineIndex in lines.indices) lines.removeAt(action.lineIndex)
            "removeContent" -> removeByContent(lines, target, true)
            "removeContentU" -> removeByContent(lines, target, false)
            "removeContentRegex" -> removeByRegex(lines, target, true)
            "removeContentRegexU" -> removeByRegex(lines, target, false)
            "removeAndInsertRegex" -> removeAndInsertRegex(lines, target, action.lineIndex, newLines, true)
            "removeAndInsertRegexU" -> removeAndInsertRegex(lines, target, action.lineIndex, newLines, false)
            "replaceLine" -> newLines.forEachIndexed { offset, line ->
                val index = action.lineIndex + offset
                if (index in lines.indices) lines[index] = line
            }
            "replaceContent" -> replaceByContent(lines, target, newLines, true)
            "replaceContentU" -> replaceByContent(lines, target, newLines, false)
            "replaceContentRegex" -> replaceByRegex(lines, target, newLines, true)
            "replaceContentRegexU" -> replaceByRegex(lines, target, newLines, false)
            "replaceWord" -> replaceWord(lines, target, newLines)
            "replaceOrInsertRegex" -> replaceOrInsertRegex(lines, target, action.lineIndex, newLines, true)
            "replaceOrInsertRegexU" -> replaceOrInsertRegex(lines, target, action.lineIndex, newLines, false)
            "setLore" -> setLore(lines, newLines, if (fromTooltip) 1 else 0, addedLines)
            else -> ZCore.debug(isDebug, "ZLore:Lore", "Unknown action: ${action.action}")
        }
    }

    private fun insertAt(lines: MutableList<Component>, lineIndex: Int, newLines: List<Component>) {
        val start = lineIndex.coerceIn(0, lines.size)
        newLines.forEachIndexed { offset, line -> lines.add(start + offset, line) }
    }

    private fun normalizeTarget(content: String, formatted: Boolean) =
        if (formatted) content else TextUtils.removeFormatting(content.lowercase()).trim()

    private fun matchesRegex(regexString: String, formatted: Boolean): (Component) -> Boolean {
        val regex = TextUtils.parseRegexString(regexString)
        return { line -> regex.matcher(processedText(line, formatted)).find() }
    }

    private fun removeByContent(lines: MutableList<Component>, content: String, formatted: Boolean) {
        val target = normalizeTarget(content, formatted)
        lines.removeIf { processedText(it, formatted) == target }
    }

    private fun removeByRegex(lines: MutableList<Component>, regexString: String, formatted: Boolean) {
        lines.removeIf(matchesRegex(regexString, formatted))
    }

    private fun removeAndInsertRegex(lines: MutableList<Component>, regexString: String, lineIndex: Int, newLines: List<Component>, formatted: Boolean) {
        val matches = matchesRegex(regexString, formatted)
        if (lines.any(matches)) lines.removeIf(matches)
        insertAt(lines, lineIndex, newLines)
    }

    private fun replaceByContent(lines: MutableList<Component>, content: String, newLines: List<Component>, formatted: Boolean) {
        val target = normalizeTarget(content, formatted)
        replaceMatching(lines, newLines) { processedText(it, formatted) == target }
    }

    private fun replaceByRegex(lines: MutableList<Component>, regexString: String, newLines: List<Component>, formatted: Boolean) {
        replaceMatching(lines, newLines, matchesRegex(regexString, formatted))
    }

    private fun replaceMatching(lines: MutableList<Component>, newLines: List<Component>, matches: (Component) -> Boolean) {
        if (newLines.isEmpty()) return
        val iterator = lines.listIterator()
        while (iterator.hasNext()) {
            if (!matches(iterator.next())) continue
            iterator.remove()
            newLines.forEach(iterator::add)
        }
    }

    private fun replaceWord(lines: MutableList<Component>, word: String, newLines: List<Component>) {
        if (newLines.isEmpty()) return
        val regex = TextUtils.literalPattern(word)
        val replacement = Matcher.quoteReplacement(newLines.joinToString("\n", transform = TextUtils::getFormattedText))
        val iterator = lines.listIterator()
        while (iterator.hasNext()) {
            val text = TextUtils.getFormattedText(iterator.next())
            val replaced = regex.matcher(text).replaceAll(replacement)
            if (replaced == text) continue
            iterator.remove()
            TextUtils.toComponentList(replaced).forEach(iterator::add)
        }
    }

    private fun replaceOrInsertRegex(lines: MutableList<Component>, regexString: String, lineIndex: Int, newLines: List<Component>, formatted: Boolean) {
        if (lines.any(matchesRegex(regexString, formatted))) {
            replaceByRegex(lines, regexString, newLines, formatted)
        } else {
            insertAt(lines, lineIndex, newLines)
        }
    }

    private fun setLore(lines: MutableList<Component>, newLines: List<Component>, firstIndex: Int, addedLines: Set<Component>) {
        for (i in lines.lastIndex downTo firstIndex) {
            if (lines[i] !in addedLines) lines.removeAt(i)
        }
        val start = firstIndex.coerceAtMost(lines.size)
        newLines.forEachIndexed { offset, line -> lines.add(start + offset, line) }
    }


    private fun stripLoreActionsFromStack(itemStack: ItemStack, moduleName: String?) {
        val nbt = ItemUtils.getCustomData(itemStack)
        if (!nbt.contains(LORE_ACTIONS_KEY)) return

        if (moduleName == null) {
            nbt.remove(LORE_ACTIONS_KEY)
        } else {
            val root = nbt.getCompound(LORE_ACTIONS_KEY).orElse(null) ?: return
            for (key in root.keySet().toList()) {
                val entry = root.getCompound(key).orElse(null)
                if (entry != null && entry.getString("moduleName").orElse(null) == moduleName) root.remove(key)
            }
            if (root.isEmpty) nbt.remove(LORE_ACTIONS_KEY) else nbt.put(LORE_ACTIONS_KEY, root)
        }
        ItemUtils.setCustomData(itemStack, nbt)
    }

    private fun stripLoreActionsFromOpenContainer(moduleName: String?) {
        val player = ZCore.getMinecraft().player ?: return
        for (slot in player.containerMenu.slots) {
            val itemStack = slot.item
            if (itemStack.isEmpty) continue
            stripLoreActionsFromStack(itemStack, moduleName)
        }
    }
}
