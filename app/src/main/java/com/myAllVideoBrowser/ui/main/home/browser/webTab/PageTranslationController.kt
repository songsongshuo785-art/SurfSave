package com.myAllVideoBrowser.ui.main.home.browser.webTab

import android.webkit.WebView
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.myAllVideoBrowser.util.web.BrowserBridgeContract
import java.util.LinkedHashMap
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Translation batches, per-document caches and reusable ML clients. No view is retained. */
internal class PageTranslationController {
    private companion object {
        private const val MAX_PAGE_TRANSLATION_CHARACTERS = 16_000
        private const val MAX_SINGLE_TRANSLATION_NODE_CHARACTERS = 16_000
        private const val MAX_PAGE_TRANSLATION_CACHE_ENTRIES = 256
        private const val MAX_PAGE_NODE_LANGUAGE_CACHE_ENTRIES = 512
        private const val MAX_CACHED_TRANSLATION_TEXT_LENGTH = 4_000
        private const val MAX_LANGUAGE_SAMPLE_LENGTH = 4_000
        private const val MAX_NODE_LANGUAGE_SAMPLE_LENGTH = 1_200
    }

    private var pageDominantLanguageResolved = false
    private var pageDominantForeignLanguage: String? = null
    private var pageDeclaredLanguage: String? = null
    private var pageTranslationStateUrl: String? = null
    private var pageLanguageIdentifier: LanguageIdentifier? = null
    private var reusableTranslator: Translator? = null
    private var reusableTranslatorSourceLanguage: String? = null
    private var reusableTranslatorTargetLanguage: String? = null
    private var reusableTranslatorModelReady = false
    private val pageNodeLanguageCache = object :
        LinkedHashMap<String, NodeLanguageCacheEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, NodeLanguageCacheEntry>?
        ): Boolean = size > MAX_PAGE_NODE_LANGUAGE_CACHE_ENTRIES
    }
    private val pageTranslationCache = object :
        LinkedHashMap<TranslationCacheKey, String>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<TranslationCacheKey, String>?
        ): Boolean = size > MAX_PAGE_TRANSLATION_CACHE_ENTRIES
    }

    data class PageTextNode(
        val id: String,
        val text: String,
        val isInViewport: Boolean
    )

    data class PageTextExtraction(
        val nodes: List<PageTextNode>,
        val hasMore: Boolean
    )

    data class TranslationNodeBatch(
        val sourceLanguage: String?,
        val nodes: List<PageTextNode>,
        val ignoredNodeIds: List<String>,
        val hasDeferredNodes: Boolean
    )

    private data class TranslationCacheKey(
        val sourceLanguage: String,
        val targetLanguage: String,
        val text: String
    )

    private data class NodeLanguageCacheEntry(
        val text: String,
        val sourceLanguage: String?
    )

    class TranslationModelDownloadException(cause: Throwable) : Exception(cause)

    fun resetDocument() {
        pageTranslationStateUrl = null
        clearPageTranslationCaches()
    }

    fun ensurePageTranslationStateForUrl(url: String) {
        if (pageTranslationStateUrl == url) return
        pageTranslationStateUrl = url
        clearPageTranslationCaches()
    }

    fun clearPageTranslationCaches() {
        pageDominantLanguageResolved = false
        pageDominantForeignLanguage = null
        pageDeclaredLanguage = null
        pageNodeLanguageCache.clear()
        pageTranslationCache.clear()
    }

    fun closeTranslationClients() {
        pageLanguageIdentifier?.close()
        pageLanguageIdentifier = null
        reusableTranslator?.close()
        reusableTranslator = null
        reusableTranslatorSourceLanguage = null
        reusableTranslatorTargetLanguage = null
        reusableTranslatorModelReady = false
    }

    suspend fun translatedNodeCount(webView: WebView): Int {
        return webView.evaluateJavascriptAwait(BrowserPageScripts.PAGE_TRANSLATED_NODE_COUNT_SCRIPT).toJsInt()
    }

    suspend fun restorePageTranslation(webView: WebView): Int {
        return webView.evaluateJavascriptAwait(BrowserPageScripts.RESTORE_PAGE_TRANSLATION_SCRIPT).toJsInt()
    }

    suspend fun extractPageTextNodes(
        webView: WebView,
        targetLanguage: String
    ): PageTextExtraction {
        val script = BrowserPageScripts.EXTRACT_TRANSLATABLE_TEXT_SCRIPT.replace(
            "TARGET_LANGUAGE",
            JSONObject.quote(targetLanguage)
        )
        val result = webView.evaluateJavascriptAwait(script)
        val jsonText = BrowserBridgeContract.decode(result, 4 * 1024 * 1024)
        if (jsonText.isBlank()) {
            return PageTextExtraction(emptyList(), false)
        }

        return withContext(Dispatchers.Default) {
            val payload = JSONObject(jsonText)
            val array = payload.optJSONArray("nodes") ?: JSONArray()
            val nodes = buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id")
                    val text = item.optString("text")
                    if (id.isNotBlank() && text.isNotBlank()) {
                        add(
                            PageTextNode(
                                id = id,
                                text = text,
                                isInViewport = item.optBoolean("visible", false)
                            )
                        )
                    }
                }
            }
            PageTextExtraction(nodes, payload.optBoolean("hasMore", false))
        }
    }

    suspend fun selectTranslationNodeBatch(
        webView: WebView,
        nodes: List<PageTextNode>,
        targetLanguage: String
    ): TranslationNodeBatch {
        val orderedNodes = withContext(Dispatchers.Default) {
            nodes.sortedByDescending { it.isInViewport }
        }
        val dominantForeignLanguage = resolvePageDominantForeignLanguage(
            webView,
            orderedNodes,
            targetLanguage
        ) ?: return TranslationNodeBatch(null, emptyList(), emptyList(), false)
        val workByNodeId = withContext(Dispatchers.Default) {
            orderedNodes.associate { node ->
                node.id to PageTranslationLanguagePolicy.resolveNodeLanguageWork(
                    text = node.text,
                    targetLanguage = targetLanguage,
                    dominantForeignLanguage = dominantForeignLanguage
                )
            }
        }

        val selectedNodes = mutableListOf<PageTextNode>()
        val ignoredNodeIds = mutableListOf<String>()
        var selectedCharacters = 0
        var individualIdentifications = 0
        var hasDeferredNodes = false
        val languageIdentifier = getOrCreateLanguageIdentifier()

        for (node in orderedNodes) {
            val cachedDecision = pageNodeLanguageCache[node.id]
                ?.takeIf { it.text == node.text }
            val sourceLanguage = if (cachedDecision != null) {
                cachedDecision.sourceLanguage
            } else {
                val resolvedLanguage = when (workByNodeId[node.id]) {
                    NodeLanguageResolution.SKIP_TARGET,
                    NodeLanguageResolution.SKIP,
                    null -> null
                    NodeLanguageResolution.USE_DOMINANT -> dominantForeignLanguage
                    NodeLanguageResolution.IDENTIFY -> {
                        if (!PageTranslationLanguagePolicy.canIdentifyAnotherNode(
                                individualIdentifications
                            )
                        ) {
                            hasDeferredNodes = true
                            continue
                        }
                        individualIdentifications++
                        val candidates = identifyLanguageCandidates(
                            languageIdentifier,
                            node.text.take(MAX_NODE_LANGUAGE_SAMPLE_LENGTH)
                        )
                        PageTranslationLanguagePolicy.selectNodeSourceLanguage(
                            text = node.text,
                            candidates = candidates,
                            targetLanguage = targetLanguage,
                            dominantForeignLanguage = dominantForeignLanguage,
                            declaredLanguage = pageDeclaredLanguage
                        )
                    }
                }
                pageNodeLanguageCache[node.id] = NodeLanguageCacheEntry(
                    text = node.text,
                    sourceLanguage = resolvedLanguage
                )
                resolvedLanguage
            }

            if (sourceLanguage != dominantForeignLanguage ||
                node.text.length > MAX_SINGLE_TRANSLATION_NODE_CHARACTERS
            ) {
                ignoredNodeIds += node.id
                continue
            }
            if (selectedCharacters + node.text.length > MAX_PAGE_TRANSLATION_CHARACTERS) {
                hasDeferredNodes = true
                continue
            }
            selectedNodes += node
            selectedCharacters += node.text.length
        }

        return TranslationNodeBatch(
            sourceLanguage = dominantForeignLanguage,
            nodes = selectedNodes,
            ignoredNodeIds = ignoredNodeIds,
            hasDeferredNodes = hasDeferredNodes
        )
    }

    private suspend fun resolvePageDominantForeignLanguage(
        webView: WebView,
        nodes: List<PageTextNode>,
        targetLanguage: String
    ): String? {
        if (pageDominantLanguageResolved) {
            return pageDominantForeignLanguage
        }

        pageDeclaredLanguage = resolveMlKitLanguage(
            BrowserBridgeContract.decode(webView.evaluateJavascriptAwait(BrowserPageScripts.PAGE_LANGUAGE_SCRIPT), 512)
        )
        val dominantSample = withContext(Dispatchers.Default) {
            nodes.asSequence()
                .filterNot {
                    PageTranslationLanguagePolicy.isClearlyTargetText(it.text, targetLanguage)
                }
                .joinToString("\n") { it.text }
                .take(MAX_LANGUAGE_SAMPLE_LENGTH)
        }
        pageDominantForeignLanguage = PageTranslationLanguagePolicy
            .selectDominantForeignLanguage(
                candidates = identifyLanguageCandidates(
                    getOrCreateLanguageIdentifier(),
                    dominantSample
                ),
                targetLanguage = targetLanguage,
                declaredLanguage = pageDeclaredLanguage
            )
        pageDominantLanguageResolved = pageDominantForeignLanguage != null
        return pageDominantForeignLanguage
    }

    private fun getOrCreateLanguageIdentifier(): LanguageIdentifier {
        return pageLanguageIdentifier ?: LanguageIdentification.getClient().also {
            pageLanguageIdentifier = it
        }
    }

    private suspend fun identifyLanguageCandidates(
        languageIdentifier: LanguageIdentifier,
        sample: String
    ): List<TranslationLanguageCandidate> {
        if (sample.isBlank()) return emptyList()
        return languageIdentifier.identifyPossibleLanguages(sample).awaitTask()
            .mapNotNull { identified ->
                resolveMlKitLanguage(identified.languageTag)?.let { language ->
                    TranslationLanguageCandidate(language, identified.confidence)
                }
            }
    }

    suspend fun translateTextNodes(
        nodes: List<PageTextNode>,
        sourceLanguage: String,
        targetLanguage: String
    ): Map<String, String> {
        val translator = getOrCreateTranslator(sourceLanguage, targetLanguage)
        if (!reusableTranslatorModelReady) {
            val conditions = DownloadConditions.Builder().build()
            try {
                translator.downloadModelIfNeeded(conditions).awaitTask()
                reusableTranslatorModelReady = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw TranslationModelDownloadException(e)
            }

        }

        val passTextCache = mutableMapOf<String, String>()
        val translations = linkedMapOf<String, String>()
        for (node in nodes) {
            val cacheKey = TranslationCacheKey(sourceLanguage, targetLanguage, node.text)
            val translated = pageTranslationCache[cacheKey]
                ?: passTextCache[node.text]
                ?: run {
                    PageTranslationLanguagePolicy.chunkText(node.text)
                        .map { chunk -> translator.translate(chunk).awaitTask() }
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                }
            if (translated.isNotBlank()) {
                passTextCache[node.text] = translated
                if (node.text.length <= MAX_CACHED_TRANSLATION_TEXT_LENGTH) {
                    pageTranslationCache[cacheKey] = translated
                }
                translations[node.id] = translated
            }
        }
        return translations
    }

    private fun getOrCreateTranslator(
        sourceLanguage: String,
        targetLanguage: String
    ): Translator {
        val currentTranslator = reusableTranslator
        if (currentTranslator != null &&
            reusableTranslatorSourceLanguage == sourceLanguage &&
            reusableTranslatorTargetLanguage == targetLanguage
        ) {
            return currentTranslator
        }

        currentTranslator?.close()
        reusableTranslator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(sourceLanguage)
                .setTargetLanguage(targetLanguage)
                .build()
        )
        reusableTranslatorSourceLanguage = sourceLanguage
        reusableTranslatorTargetLanguage = targetLanguage
        reusableTranslatorModelReady = false
        return checkNotNull(reusableTranslator)
    }

    suspend fun markIgnoredPageNodes(
        webView: WebView,
        nodeIds: List<String>,
        targetLanguage: String
    ) {
        if (nodeIds.isEmpty()) return
        val ids = JSONArray()
        nodeIds.forEach(ids::put)
        val serializedIds = JSONObject.quote(ids.toString())
        val serializedTargetLanguage = JSONObject.quote(targetLanguage)
        webView.evaluateJavascriptAwait(
            """
                (function(serializedIds, targetLanguage) {
                    var ids = JSON.parse(serializedIds || '[]');
                    var lookup = Object.create(null);
                    for (var index = 0; index < ids.length; index++) lookup[ids[index]] = true;
                    var walker = document.createTreeWalker(
                        document.body || document.documentElement,
                        NodeFilter.SHOW_TEXT
                    );
                    while (walker.nextNode()) {
                        var node = walker.currentNode;
                        if (lookup[node.__superxTranslateId]) {
                            node.__superxTranslationIgnoredTarget = targetLanguage;
                            node.__superxTranslationIgnoredValue = node.nodeValue;
                        }
                    }
                    return true;
                })($serializedIds, $serializedTargetLanguage)
            """.trimIndent()
        )
    }

    suspend fun applyPageTranslations(
        webView: WebView,
        translations: Map<String, String>,
        targetLanguage: String
    ): Int {
        val payload = JSONObject()
        translations.forEach { (id, translatedText) ->
            payload.put(id, translatedText)
        }

        return webView.evaluateJavascriptAwait(
            buildApplyTranslationsScript(payload, targetLanguage)
        ).toJsInt()
    }

    private fun buildApplyTranslationsScript(payload: JSONObject, targetLanguage: String): String {
        val serializedPayload = JSONObject.quote(payload.toString())
        val serializedTargetLanguage = JSONObject.quote(targetLanguage)
        return """
            (function(serializedTranslations, targetLanguage) {
                var translations = JSON.parse(serializedTranslations || '{}');
                var metaStore = window.__superxTranslateMeta || {};
                var changed = 0;
                var walker = document.createTreeWalker(
                    document.body || document.documentElement,
                    NodeFilter.SHOW_TEXT
                );

                while (walker.nextNode()) {
                    var node = walker.currentNode;
                    var id = node.__superxTranslateId;
                    if (!id || !Object.prototype.hasOwnProperty.call(translations, id)) {
                        continue;
                    }

                    var translated = translations[id];
                    var meta = metaStore[id] || { prefix: '', suffix: '' };
                    var translatedValue = (meta.prefix || '') + translated + (meta.suffix || '');
                    node.nodeValue = translatedValue;
                    node.__superxTranslateTarget = targetLanguage;
                    node.__superxTranslatedValue = translatedValue;
                    changed++;
                }

                return changed;
            })($serializedPayload, $serializedTargetLanguage)
        """.trimIndent()
    }

    fun getTargetTranslateLanguage(): String {
        val localeTag = Locale.getDefault().toLanguageTag()
        return resolveMlKitLanguage(localeTag) ?: TranslateLanguage.CHINESE
    }

    private fun resolveMlKitLanguage(languageTag: String?): String? {
        val normalized = languageTag?.trim()?.takeIf { it.isNotBlank() && it != "und" }
            ?: return null

        return TranslateLanguage.fromLanguageTag(normalized)
            ?: TranslateLanguage.fromLanguageTag(normalized.substringBefore("-"))
    }

    private suspend fun WebView.evaluateJavascriptAwait(script: String): String {
        return suspendCancellableCoroutine { continuation ->
            evaluateJavascript(script) { result ->
                if (continuation.isActive) {
                    continuation.resume(result ?: "null")
                }
            }
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T {
        return suspendCancellableCoroutine { continuation ->
            addOnSuccessListener { result ->
                if (continuation.isActive) {
                    continuation.resume(result)
                }
            }
            addOnFailureListener { exception ->
                if (continuation.isActive) {
                    continuation.resumeWithException(exception)
                }
            }
        }
    }

    private fun String.toJsInt(): Int {
        return trim().trim('"').toIntOrNull() ?: 0
    }
}
