package com.hippo.ehviewer.download

import com.ehviewer.core.model.TagNamespace

/**
 * The names the site accepts for a tag namespace, and what each stands for.
 *
 * The alternates are the site's own: `c`/`char` are a character and `cos` a
 * cosplayer, `circle` a group, `series` a parody.
 */
private val namespaces: Map<String, TagNamespace> = buildMap {
    fun put(namespace: TagNamespace, vararg names: String) = names.forEach { put(it, namespace) }
    put(TagNamespace.Artist, "artist", "a")
    put(TagNamespace.Character, "character", "c", "char")
    put(TagNamespace.Cosplayer, "cosplayer", "cos")
    put(TagNamespace.Female, "female", "f")
    put(TagNamespace.Group, "group", "g", "circle")
    put(TagNamespace.Language, "language", "l", "lang")
    put(TagNamespace.Location, "location", "loc")
    put(TagNamespace.Male, "male", "m")
    put(TagNamespace.Mixed, "mixed", "x")
    put(TagNamespace.Other, "other", "o")
    put(TagNamespace.Parody, "parody", "p", "series")
    put(TagNamespace.Reclass, "reclass", "r")
}

/** Which namespace a stored tag's prefix, or a term's, stands for. */
private fun namespaceOf(name: String) = namespaces[name]

private val tagPrefixes = setOf("tag")
private val weakPrefixes = setOf("weak")
private val titlePrefixes = setOf("title", "t")
private val uploaderPrefixes = setOf("uploader", "u", "up")
private val gidPrefixes = setOf("gid", "id")
private val classPrefixes = setOf("class", "category", "cl", "cls", "cat")
private val labelPrefixes = setOf("label", "lb", "lab")

/** The qualifiers that name something no local library holds. */
private val neverPrefixes = setOf("comment", "favnote", "uploaduid")

/**
 * What the search bar can offer for the word being typed.
 *
 * Kept beside the syntax it completes: these are the parser's own names, so a
 * qualifier added there is a qualifier completed here.
 */
internal object DownloadCompletions {
    /** Every prefix a term may start with, each with its colon. */
    val prefixes: List<String> = (
        namespaces.keys + tagPrefixes + weakPrefixes + titlePrefixes + uploaderPrefixes +
            gidPrefixes + classPrefixes + labelPrefixes + neverPrefixes
        ).map { "$it:" }
        .sortedByDescending { it.length }

    /** The prefix [word] already carries, if any. */
    fun prefixOf(word: String): String? = prefixes.firstOrNull { word.startsWith(it) }

    /** Whether what follows [prefix] is a category name. */
    fun isClass(prefix: String) = prefix.dropLast(1) in classPrefixes

    /** Whether what follows [prefix] is an uploader. */
    fun isUploader(prefix: String) = prefix.dropLast(1) in uploaderPrefixes

    /** Whether what follows [prefix] is the name of a download label. */
    fun isLabel(prefix: String) = prefix.dropLast(1) in labelPrefixes

    /** Whether what follows [prefix] is an artist the library may already know. */
    fun isArtist(prefix: String) = namespaceOf(prefix.dropLast(1)) === TagNamespace.Artist

    /** Whether what follows [prefix] is a group the library may already know. */
    fun isGroup(prefix: String) = namespaceOf(prefix.dropLast(1)) === TagNamespace.Group

    /**
     * The qualifiers a site search has never heard of: this page's own, plus the
     * short forms only this parser gives them.
     */
    private val localOnly = classPrefixes + labelPrefixes + setOf("t", "u", "up", "id")

    /**
     * Whether [query] is written in something only this page's search understands.
     *
     * Such a query belongs in the history of this screen and is noise in the
     * history of a page that hands its keyword to the site: `cl:misc` there finds
     * nothing, and the user has no way to tell why.
     */
    fun usesLocalOnly(query: String): Boolean = normalize(query).split(' ', ',').any { word ->
        val bare = word.trimStart('-', '~')
        localOnly.any { bare.startsWith("$it:") }
    }
}

/**
 * A gallery query written the way the site's search box takes it, matched against
 * what a download entry already carries.
 *
 * The downloads screen used to match its keyword as one plain substring over the
 * title and the tags, which meant the syntax the site accepts -- and that
 * `ComicInfo.xml` is written with -- found nothing: `f:maid` is not a substring of
 * the stored `female:maid`, and a tag of two words could not be said at all.
 *
 * Supported, because a local library can answer it:
 *
 * - terms are separated by spaces (commas are ignored) and AND'ed together;
 * - `-term` excludes, `~term` joins the terms that carry it into one OR group;
 * - `"two words"` and `two_words` are one term;
 * - a trailing `$` asks for the whole name instead of a part of it, and restricts
 *   the term to tags, as the site does;
 * - a trailing `*` or `%` is a wildcard, which is what a part match already is;
 * - `f:`/`female:` and the site's other namespaces and their alternates search
 *   tags, `tag:` searches them all, `title:`, `uploader:`, `gid:` and `class:`
 *   search those columns, `label:` the download label -- which the search bar
 *   already writes into the field as a suggestion -- and a term with no namespace
 *   searches tags and both titles;
 * - the qualifiers that have one also take a short form: `t:`, `u:`/`up:`,
 *   `id:`, `cl:`/`cls:`/`cat:` and `lb:`/`lab:`. `c:`, `l:` and `g:` are the
 *   site's character, language and group namespaces, so they cannot be borrowed.
 *
 * Deliberate differences from the site: a part match is a substring here where it
 * is a prefix there, which only ever matches more; `weak:` ignores the power it
 * asks for, because nothing local records one; `comment:`, `favnote:` and
 * `uploaduid:` match nothing, because nothing local holds them; and the site's
 * limits -- five terms, one search every three seconds -- are not reproduced.
 *
 * Full-width characters are folded to half-width on both sides before anything is
 * compared: an IME that turns `:` into `：` should not turn a namespace into part
 * of the name.
 */
internal class DownloadQuery private constructor(private val terms: List<Term>) {
    val isEmpty: Boolean
        get() = terms.isEmpty()

    fun matches(target: SearchTarget): Boolean {
        var hasOr = false
        var orMatched = false
        for (term in terms) {
            if (term.orGroup) {
                hasOr = true
                if (term.hits(target)) orMatched = true
            } else if (!term.hits(target)) {
                return false
            }
        }
        return !hasOr || orMatched
    }

    private enum class Kind { ANY, TAG, TITLE, UPLOADER, CLASS, LABEL, GID, NEVER }

    private class Term(
        val kind: Kind,
        /** The namespace asked for, when the term named one that is a tag's. */
        val namespace: TagNamespace?,
        val value: String,
        val exact: Boolean,
        val negated: Boolean,
        val orGroup: Boolean,
    ) {
        /** The value with the characters a category name is compared without. */
        private val category = categoryKey(value)

        fun hits(target: SearchTarget): Boolean {
            val hit = when (kind) {
                Kind.ANY -> part(target.title) || part(target.titleJpn) || target.tags.any(::tag)
                Kind.TAG -> target.tags.any(::tag)
                Kind.TITLE -> part(target.title) || part(target.titleJpn)
                Kind.UPLOADER -> part(target.uploader)
                Kind.CLASS -> target.categories.any { if (exact) it == category else it.contains(category) }
                Kind.LABEL -> part(target.label)
                Kind.GID -> value.toLongOrNull() == target.gid
                Kind.NEVER -> false
            }
            return hit != negated
        }

        /** A part of one of the plain text fields, already normalized. */
        private fun part(haystack: String?) = haystack != null && if (exact) haystack == value else haystack.contains(value)

        /**
         * A stored tag, `namespace:name` or a bare name.
         *
         * A tag recorded without a namespace -- which is what reading
         * `ComicInfo.xml` back gives for everything but the three namespaces it
         * prefixes itself -- cannot be told apart from one in the namespace that
         * was asked for, so it answers for all of them.
         */
        private fun tag(tag: String): Boolean {
            val stored = namespaceOf(tag.substringBefore(':', ""))
            if (namespace != null && stored != null && stored != namespace) return false
            return part(tag.substringAfter(':', tag))
        }
    }

    companion object {
        fun parse(query: String): DownloadQuery {
            val text = normalize(query)
            val terms = mutableListOf<Term>()
            var i = 0

            /** The value of a term: a quoted string, or everything up to a separator. */
            fun value(): String {
                if (i < text.length && text[i] == '"') {
                    i++
                    val start = i
                    while (i < text.length && text[i] != '"') i++
                    val raw = text.substring(start, i)
                    if (i < text.length) i++ // the closing quote
                    return raw
                }
                val start = i
                while (i < text.length && !text[i].isWhitespace() && text[i] != ',') i++
                return text.substring(start, i)
            }

            while (true) {
                while (i < text.length && (text[i].isWhitespace() || text[i] == ',')) i++
                if (i >= text.length) break
                var negated = false
                var or = false
                while (i < text.length && (text[i] == '-' || text[i] == '~')) {
                    if (text[i] == '-') negated = true else or = true
                    i++
                }
                val headStart = i
                while (i < text.length && !text[i].isWhitespace() && text[i] != ',' && text[i] != ':' && text[i] != '"') i++
                val head = text.substring(headStart, i)
                val colon = head.isNotEmpty() && i < text.length && text[i] == ':'
                val prefix: String?
                val name: String
                when {
                    colon -> {
                        prefix = head
                        i++ // the colon
                        name = value()
                    }
                    head.isNotEmpty() -> {
                        prefix = null
                        name = head
                    }
                    else -> {
                        prefix = null
                        name = value()
                    }
                }
                var term = name.replace('_', ' ').trim()
                var exact = false
                if (term.endsWith('$')) {
                    exact = true
                    term = term.dropLast(1).trimEnd()
                }
                term = term.trimEnd('*', '%').trim()
                if (term.isEmpty()) continue
                val namespace = prefix?.let(::namespaceOf)
                // `weak:` asks for a tag's power, which nothing local records, so
                // the qualifier is dropped and the term matched as a plain tag.
                var kind = when {
                    prefix == null -> Kind.ANY
                    namespace != null -> Kind.TAG
                    prefix in tagPrefixes || prefix in weakPrefixes -> Kind.TAG
                    prefix in titlePrefixes -> Kind.TITLE
                    prefix in uploaderPrefixes -> Kind.UPLOADER
                    prefix in gidPrefixes -> Kind.GID
                    prefix in classPrefixes -> Kind.CLASS
                    prefix in labelPrefixes -> Kind.LABEL
                    prefix in neverPrefixes -> Kind.NEVER
                    else -> Kind.ANY
                }
                if (kind == Kind.ANY && prefix != null) {
                    // Not a namespace: the colon belongs to the term, so it is
                    // matched as one -- which for `comment:x` is nothing.
                    term = "$prefix:$term"
                } else if (kind == Kind.ANY && exact) {
                    // `$` searches tags only, as on the site: nothing else can be
                    // said to be "exactly" this name.
                    kind = Kind.TAG
                }
                // `weak:` and `tag:` may be followed by a namespace of their own.
                val nested = if (kind == Kind.TAG && namespace == null) namespaceOf(term.substringBefore(':', "")) else null
                terms += Term(
                    kind = kind,
                    namespace = namespace ?: nested,
                    value = if (nested == null) term else term.substringAfter(':'),
                    exact = exact,
                    negated = negated,
                    orGroup = or && !negated,
                )
            }
            return DownloadQuery(terms)
        }
    }
}

/**
 * What a query is matched against: one download entry's own columns, in the form
 * the comparisons want.
 *
 * Normalized on the way in, once per entry, rather than on every comparison.
 */
internal class SearchTarget(
    val gid: Long,
    title: String?,
    titleJpn: String?,
    uploader: String?,
    categories: List<String>,
    tags: List<String>,
    label: String? = null,
) {
    val title = title?.let(::normalize)
    val titleJpn = titleJpn?.let(::normalize)
    val uploader = uploader?.let(::normalize)
    val categories = categories.map(::categoryKey)
    val tags = tags.map(::normalize)
    val label = label?.let(::normalize)
}

/**
 * The form both sides of a comparison are put in: lower case, half-width
 * characters, and the space-like characters an IME produces folded to a space.
 */
private fun normalize(text: String): String = buildString(text.length) {
    for (c in text) {
        when {
            c == '\u3000' -> append(' ')
            c == '\u201C' || c == '\u201D' -> append('"')
            c in '\uFF01'..'\uFF5E' -> append(c - 0xFEE0)
            else -> append(c)
        }
    }
}.lowercase()

/**
 * A category name with the characters dropped that its spellings disagree about:
 * the site says `Artist CG`, the app stores `artistcg`, and a user types
 * `artist cg` or `artist-cg`.
 */
private fun categoryKey(text: String) = normalize(text).filterNot { it == ' ' || it == '-' || it == '_' }
