package com.payjoy.status

import android.content.Context
import android.util.Log
import android.util.LruCache
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/**
 * Offline matcher for the adult domain blocklist.
 *
 * Only a hostname is ever matched, and only the host of an address the browser actually
 * navigated to is offered here. A search query, a window title, a page paragraph or a word
 * the user is still typing is never a block reason, so searching for an adult term on
 * google.com is allowed while opening the site itself is not.
 *
 * Domains match the host itself or any subdomain (m.example.com matches example.com).
 * On top of the list, any host label carrying an adult brand root blocks too, so the
 * mirror / numbered clones a search result really opens (`xhamster46.desicategories.com`,
 * `xhamster19.com`, `amp.xhamp.net`) cannot slip through just because nobody added them.
 */
object AdultFilter {
  @Volatile private var domains: Set<String> = emptySet()

  private class AssetIndex(val hi: LongArray, val lo: LongArray)
  @Volatile private var assetIndex: AssetIndex? = null
  private val assetLoadStarted = AtomicBoolean(false)
  private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

  private const val ASSET_NAME = "adult_domains.bin"
  private const val ASSET_MAGIC = "HAD1"

  /**
   * Chromium prepends a Left-to-Right mark to URL bar text on RTL-capable builds. It is not
   * part of the address and would hide the host from an anchored match.
   */
  private const val LEFT_TO_RIGHT_MARK = "\u200E"

  /**
   * The address the URL bar is showing, anchored at the start of the text and requiring a
   * real TLD. A bare word, a search query or a sentence never matches, which is what keeps
   * typing in the address bar harmless.
   */
  private val URL_EXTRACT_REGEX = Regex(
    "^\\u200E?(?:https?://)?((?:[\\p{L}\\p{N}_-]+\\.)+\\p{L}[\\p{L}\\p{N}-]+(?::\\d+)?)(?:[/?#]|$)"
  )

  /** Mobile prefixes that address the same site as the bare host. */
  private val MOBILE_PREFIXES = listOf("www.", "m.", "mobile.")

  /**
   * Core adult brand roots. Search results for an adult term open numbered mirrors and
   * re-hosted clones far more often than the canonical site (`xhamster46.desicategories.com`,
   * `xhamster19.com`, `xhamster2.com`, `amp.xhamp.net`), and none of those is a domain any
   * static list can keep up with. A host label that *contains* one of these roots is that
   * site, whatever domain it was parked on.
   */
  private val ADULT_BRAND_STEMS = listOf(
    "xhamster",
    "xhamp",
    "xvideos",
    "xnxx",
    "pornhub",
    "redtube",
    "youporn",
    "spankbang",
    "xmaster",
    "chaturbate",
    "stripchat",
    "brazzers",
    "eporner",
    "hqporner",
    "beeg",
    "tnaflix",
    "motherless",
    "rule34",
    "nhentai",
    "hanime"
  )

  /**
   * Stay Focused's own host pattern (`Lum4.i` in `11classess.dex`): the host must end with a
   * letter and be followed by a real path / query / fragment separator, so a word, a query
   * or a half-typed host can never be read as an address.
   */
  private val STAY_FOCUSED_URL_PATTERN: Pattern = Pattern.compile(
    "^\\u200E?(?:https?://)?((?:[\\p{L}\\p{N}_-]+\\.)+\\p{L}[\\p{L}\\p{N}-]+(?::\\d+)?)[/?#]"
  )

  /** The exact extractor's own cache, sized like the DEX's `LruCache(200)`. */
  private val stayFocusedHostCache = LruCache<String, String>(STAY_FOCUSED_CACHE_SIZE)

  private const val STAY_FOCUSED_CACHE_SIZE = 200

  /**
   * Every distinct URL bar text is normalized once. The accessibility service sees the same
   * string on event after event (180 ms apart), so re-running the regexes on it every time
   * is pure waste. `""` is the sentinel for "no host in this text", because LruCache cannot
   * hold null values.
   */
  private val hostCache = LruCache<String, String>(HOST_CACHE_SIZE)

  private const val HOST_CACHE_SIZE = 128

  /** Root-domain aliases of the same service, so a watched site covers its short links. */
  private val DOMAIN_ALIASES = mapOf(
    "t.me" to "telegram.org",
    "telegram.me" to "telegram.org",
    "telegram.dog" to "telegram.org"
  )

  private val hostRegex = Regex(
    "(?i)(?<![\\p{L}\\p{N}@._-])((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24})(?![\\p{L}\\p{N}-])"
  )

  @Synchronized
  fun update(domainList: List<String>) {
    domains = domainList.asSequence()
      .map { normalizeDomain(it) }
      .filter { it.isNotEmpty() }
      .toSet()
  }

  /**
   * True when [host] is a blocked adult domain, a subdomain of one, or any domain whose
   * labels carry an adult brand root (mirrors and numbered clones included).
   */
  fun isAdultHost(host: String): Boolean {
    val normalized = normalizeDomain(host)
    if (normalized.isEmpty()) return false
    if (hasAdultBrandLabel(normalized)) return true
    val set = domains
    return isBlockedHost(normalized, set)
  }

  /**
   * Loads the compressed offline adult index once on a daemon thread. Any failure clears the
   * in-progress flag so a later call can retry instead of leaving the index permanently absent.
   */
  fun loadAssetIndexAsync(context: Context) {
    if (assetIndex != null) return
    if (assetLoadStarted.compareAndSet(false, true)) {
      val appContext = context.applicationContext
      Thread({ loadAssetIndexSync(appContext) }, "habit-adult-index").apply {
        isDaemon = true
        start()
      }
    }
  }

  @Synchronized
  private fun loadAssetIndexSync(context: Context) {
    if (assetIndex != null) return
    try {
      context.assets.open(ASSET_NAME).use { stream ->
        DataInputStream(BufferedInputStream(stream, 65536)).use { dis ->
          val magic = ByteArray(4)
          dis.readFully(magic)
          if (String(magic, Charsets.US_ASCII) != ASSET_MAGIC) {
            throw IllegalStateException("Bad adult index magic")
          }
          val count = dis.readInt()
          if (count < 0) throw IllegalStateException("Bad adult index count: $count")
          val hi = LongArray(count)
          val lo = LongArray(count)
          for (i in 0 until count) {
            hi[i] = dis.readLong()
            lo[i] = dis.readLong()
          }
          assetIndex = AssetIndex(hi, lo)
          Log.i("AdultFilter", "Loaded $count offline adult domains")
        }
      }
    } catch (error: Throwable) {
      Log.w("AdultFilter", "Failed to load offline adult domains: ${error.message}")
      assetLoadStarted.set(false)
    }
  }

  fun loadedAssetCount(): Int = assetIndex?.hi?.size ?: 0

  private fun binarySearch128(host: String): Boolean {
    val index = assetIndex ?: return false
    val digest = sha256Local.get()!!.digest(host.toByteArray(Charsets.UTF_8))
    val bb = ByteBuffer.wrap(digest)
    val targetHi = bb.long
    val targetLo = bb.long
    val hiArr = index.hi
    val loArr = index.lo
    var low = 0
    var high = hiArr.size - 1
    while (low <= high) {
      val mid = (low + high) ushr 1
      val midHi = hiArr[mid]
      if (midHi < targetHi) {
        low = mid + 1
      } else if (midHi > targetHi) {
        high = mid - 1
      } else {
        val midLo = loArr[mid]
        if (midLo < targetLo) {
          low = mid + 1
        } else if (midLo > targetLo) {
          high = mid - 1
        } else {
          return true
        }
      }
    }
    return false
  }

  /**
   * True when one host label carries an adult brand root.
   *
   * Every label except the public suffix is checked, so `xhamster46.desicategories.com`,
   * `xhamster19.com` and `amp.xhamp.net` all block while a TLD can never match on its own.
   * The check is per label, not per host: `notxhamster.example` is a label that carries the
   * root and is blocked too, which is the fail-closed choice for a filter like this one.
   */
  private fun hasAdultBrandLabel(host: String): Boolean {
    val labels = host.split('.')
    // The last label is the TLD / public suffix; a brand root never decides on it alone.
    for (index in 0 until labels.size - 1) {
      val label = labels[index]
      if (label.isEmpty()) continue
      if (ADULT_BRAND_STEMS.any { stem -> label.contains(stem) }) return true
    }
    return false
  }

  /**
   * The monitored AI website [host] belongs to, or null.
   *
   * Matching is flexible in both directions of what the user configured: a host of
   * `web.telegram.org` or `k.telegram.org` matches a monitored `telegram.org` (and vice
   * versa), and the known aliases of a service match each other, so adding `telegram.org`
   * also covers `t.me`. The stored entry itself is returned, so a block can name exactly
   * what the user added.
   */
  fun monitoredDomainFor(host: String, domains: List<String>): String? {
    if (domains.isEmpty()) return null
    val wanted = domainVariants(host)
    if (wanted.isEmpty()) return null
    for (entry in domains) {
      if (domainVariants(entry).any { it in wanted }) return entry
    }
    return null
  }

  /**
   * [value]'s host plus every parent domain it belongs to, with each known service alias
   * added as it is reached: `web.telegram.org` -> `web.telegram.org`, `telegram.org`;
   * `t.me` -> `t.me`, `telegram.org`. A bare TLD is never a variant, so watching
   * `telegram.org` cannot match an unrelated `something.org`.
   */
  private fun domainVariants(value: String): Set<String> {
    val variants = LinkedHashSet<String>()
    var candidate = normalizeDomain(value)
    while (candidate.isNotEmpty()) {
      variants.add(candidate)
      DOMAIN_ALIASES[candidate]?.let { variants.add(it) }
      val dot = candidate.indexOf('.')
      if (dot < 0) break
      // Keep stripping labels only while the parent still has a dot (a real domain).
      val parent = candidate.substring(dot + 1)
      if (!parent.contains('.')) break
      candidate = parent
    }
    return variants
  }

  /**
   * Host of the address a browser actually loaded, read from its URL bar, or null.
   *
   * A URL bar also shows the running search query while the user types ("xhamster 2025 most
   * viewed video"), so anything holding whitespace is a query rather than a navigation
   * target and can never block. `https://web.telegram.org/a/#123` becomes
   * `web.telegram.org`.
   */
  fun navigatedHost(value: String): String? = extractStayFocusedHost(value)

  /**
   * Stay Focused's exact host extractor (`Lum4.i`, `0000..006c`), ported line for line.
   *
   * The rules are the DEX's own:
   *  - nothing without a dot is an address;
   *  - the safe redirect page (`sfb=blk`) is never a navigation target;
   *  - text with a space before its first slash is a search query, not a URL;
   *  - the host comes from [STAY_FOCUSED_URL_PATTERN] first, then from `java.net.URI`;
   *  - `www.` / `m.` / `mobile.` are the same site, and the last label must hold a real TLD.
   *
   * The result is cached per input string, with `""` as the "no host" sentinel because an
   * `LruCache` cannot store nulls.
   */
  fun extractStayFocusedHost(rawInput: String?): String? {
    if (rawInput == null) return null
    val trimmedInput = rawInput.trim()
    if (trimmedInput.isEmpty() || !trimmedInput.contains(".")) return null
    if (trimmedInput.contains("sfb=blk", ignoreCase = true)) return null
    // Reject multi-word search queries that have spaces before the first slash.
    val firstSpace = trimmedInput.indexOf(' ')
    val firstSlash = trimmedInput.indexOf('/')
    if (firstSpace != -1 && (firstSlash == -1 || firstSpace < firstSlash)) return null

    val cached = stayFocusedHostCache.get(trimmedInput)
    if (cached != null) return if (cached.isEmpty()) null else cached

    var candidate = trimmedInput
    val matcher = STAY_FOCUSED_URL_PATTERN.matcher(candidate)
    if (matcher.find()) {
      candidate = matcher.group(1) ?: candidate
    }
    if (!candidate.contains("://")) {
      candidate = "http://$candidate"
    }
    candidate = candidate.replace("\u200e", "").replace("\u200E", "")
    val host = try {
      val uri = URI(candidate)
      uri.host ?: uri.authority
    } catch (error: Throwable) {
      null
    }
    if (host.isNullOrBlank() || !host.contains(".")) {
      stayFocusedHostCache.put(trimmedInput, "")
      return null
    }
    val normalized = host
      .lowercase(Locale.ROOT)
      .trim()
      .replaceFirst(Regex("^www\\."), "")
      .replaceFirst(Regex("^m\\."), "")
      .replaceFirst(Regex("^mobile\\."), "")
    // Verify a valid TLD (at least 2 characters after the last dot).
    val lastDot = normalized.lastIndexOf('.')
    if (lastDot <= 0 || lastDot >= normalized.length - 2) {
      stayFocusedHostCache.put(trimmedInput, "")
      return null
    }
    stayFocusedHostCache.put(trimmedInput, normalized)
    return normalized
  }

  /**
   * Host of a URL, a domain or a browser URL bar text, or null when the text has none.
   * `https://web.telegram.org/a/#123` becomes `web.telegram.org`.
   */
  fun hostOf(value: String): String? {
    val text = value.trim()
    if (text.isEmpty()) return null
    hostCache.get(text)?.let { return it.ifEmpty { null } }
    val lowered = (if (text.contains('%')) decodeSafe(text) else text)
      .replace(LEFT_TO_RIGHT_MARK, "")
      .lowercase()
    val host = extractHost(lowered)
    hostCache.put(text, host ?: "")
    return host
  }

  /**
   * Host of [lowered], anchored at the start of the text first and only then by a loose
   * search. The anchored pass is what keeps a sentence ("Turn on Incognito mode") from
   * yielding a host; the loose pass keeps vendor URL bar wrappers working, exactly as the
   * filter behaved before the anchored pattern existed.
   */
  private fun extractHost(lowered: String): String? {
    val match = URL_EXTRACT_REGEX.find(lowered) ?: hostRegex.find(lowered) ?: return null
    return stripMobilePrefix(match.groupValues[1].trimEnd('.'))
  }

  /** `www.` / `m.` / `mobile.` all address the same site as the bare host. */
  private fun stripMobilePrefix(host: String): String {
    var value = host
    // One pass is enough: "m.m.example.com" is not a real pattern, and a loop could hide
    // a host that genuinely starts with "m.".
    for (prefix in MOBILE_PREFIXES) {
      if (value.startsWith(prefix) && value.length > prefix.length) {
        value = value.substring(prefix.length)
        break
      }
    }
    return value
  }

  private fun isBlockedHost(host: String, set: Set<String>): Boolean {
    if (set.contains(host) || binarySearch128(host)) return true
    var candidate = host
    var dot = candidate.indexOf('.')
    while (dot >= 0) {
      candidate = candidate.substring(dot + 1)
      if (!candidate.contains('.')) break
      if (set.contains(candidate) || binarySearch128(candidate)) return true
      dot = candidate.indexOf('.')
    }
    return false
  }

  /** Cleans user input into a bare lowercase hostname: no scheme, `www.`, path or port. */
  fun normalizeDomain(value: String): String {
    var domain = value.trim().lowercase()
    for (prefix in listOf("https://", "http://", "www.")) {
      if (domain.startsWith(prefix)) domain = domain.substring(prefix.length)
    }
    val cut = domain.indexOfAny(charArrayOf('/', '?', '#', ':', ' '))
    if (cut >= 0) domain = domain.substring(0, cut)
    return domain.trim('.')
  }

  private fun decodeSafe(text: String): String {
    return try {
      URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
    } catch (error: Throwable) {
      text
    }
  }
}
