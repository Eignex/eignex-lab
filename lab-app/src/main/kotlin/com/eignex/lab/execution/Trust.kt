package com.eignex.lab.execution

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** A commit the lab refuses to build: its code came from no trusted user. Not retried. */
class UntrustedCommit(message: String) : IllegalArgumentException(message), NotRetryable

/**
 * Which commits the lab builds and runs: a commit on `main`, or one on a branch every push to which a trusted GitHub
 * user made ([Config.trustedUsers]). Who pushed comes from GitHub's repository activity, which records the actor of
 * each branch creation, push, force push and merge; a commit's author and committer names are whatever its maker
 * typed, so they prove nothing. A commit is checked when a job is planned, after its ref is resolved, so a branch
 * moved since the job was queued is checked as it is then; a submitted branch is also checked at once
 * ([requireBranch]). Anything unknown fails closed: a branch with no recorded activity, or GitHub not answering.
 */
class Trust private constructor(
    private val trusted: Set<String>,
    private val repoUrl: String,
    /** Runs git in the lab's mirror and returns its exit and output. */
    private val git: (List<String>) -> Pair<Int, String>,
    /** GETs a GitHub API path (`/repos/...`) and returns its body plus optional cursor-based next path. */
    private val githubPage: GithubPageClient,
) {
    /** Backward-compatible constructor for tests or callers returning only response bodies. */
    constructor(
        trusted: Set<String>,
        repoUrl: String,
        git: (List<String>) -> Pair<Int, String>,
        github: (String) -> String,
    ) : this(trusted, repoUrl, git, GithubPageClient { path -> GithubPage(github(path)) })

    data class GithubPage(val body: String, val nextPath: String? = null)
    fun interface GithubPageClient { operator fun invoke(path: String): GithubPage }

    private val verified: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var repositoryCheckedAt: Long = 0

    /** The repository's `owner/name`, from its GitHub URL; null for another repository, where only `main` runs. */
    private val slug: String? = Regex("github\\.com[/:]([^/]+/[^/]+?)(\\.git)?/?$").find(repoUrl)?.groupValues?.get(1)

    /** Confirm GitHub still owns this slug; transferred repositories and redirects fail closed. */
    fun requireRepository(refresh: Boolean = false) {
        val repository = slug ?: return
        Repositories.requireAllowed(repository)
        if (!refresh && System.currentTimeMillis() - repositoryCheckedAt < BRANCH_TTL_MS) return
        val actual = Json.parseToJsonElement(githubPage("/repos/$repository").body) as JsonObject
        if (actual["full_name"]?.jsonPrimitive?.content?.equals(repository, ignoreCase = true) != true)
            throw UntrustedCommit("repository $repository is no longer owned at that Eignex slug")
        repositoryCheckedAt = System.currentTimeMillis()
    }

    /** Fails with [UntrustedCommit] unless [sha] is on `main` or on a branch only trusted users pushed to. */
    fun requireCommit(sha: String, ref: String) {
        requireRepository()
        if (sha in verified) return
        if (git(listOf("merge-base", "--is-ancestor", sha, MAIN)).first == 0) {
            verified += sha
            return
        }
        val branches = git(listOf("for-each-ref", "--contains", sha, "--format=%(refname:short)", "refs/heads")).second
            .lines().map { it.trim() }.filter { it.isNotEmpty() && it != MAIN }
        val reasons = branches.map { branch -> branch to untrustedPushers(branch) }
        if (reasons.any { it.second.isEmpty() }) {
            verified += sha
            return
        }
        throw UntrustedCommit(
            "refusing to build $ref (${sha.take(SHORT)}): it is not on $MAIN" +
                (if (branches.isEmpty()) " nor on any branch of ${slug ?: repoUrl}" else ", and every branch holding it had a push by someone other than " +
                    "${trusted.sorted().joinToString()}: " + reasons.joinToString("; ") { (b, who) -> "$b by ${who.joinToString()}" }),
        )
    }

    /** Fails with [UntrustedCommit] when [branch], other than `main`, had a push by anyone but a trusted user. */
    fun requireBranch(branch: String) {
        requireRepository()
        if (branch == MAIN) return
        val who = untrustedPushers(branch)
        if (who.isNotEmpty()) {
            throw UntrustedCommit("refusing $branch: pushed to by ${who.joinToString()}, not only by ${trusted.sorted().joinToString()}")
        }
    }

    private val pushers = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /** Who besides the trusted users pushed to [branch], read at most every [BRANCH_TTL_MS]; a branch with no recorded
     *  activity counts as pushed by nobody known. */
    private fun untrustedPushers(branch: String): List<String> {
        pushers[branch]?.takeIf { System.currentTimeMillis() - it.first < BRANCH_TTL_MS }?.let { return it.second }
        return readPushers(branch).also { pushers[branch] = System.currentTimeMillis() to it }
    }

    private fun readPushers(branch: String): List<String> {
        val slug = slug ?: throw UntrustedCommit("cannot tell who pushed $branch: $repoUrl is not on GitHub, so only $MAIN runs")
        val ref = java.net.URLEncoder.encode("refs/heads/$branch", Charsets.UTF_8)
        val actors = ArrayList<String>()
        val visited = HashSet<String>()
        var next: String? = "/repos/$slug/activity?ref=$ref&per_page=$PAGE"
        var pages = 0
        while (next != null) {
            if (pages >= MAX_PAGES) {
                return listOf("GitHub activity history truncated after $MAX_PAGES pages")
            }
            if (!visited.add(next)) {
                return listOf("GitHub activity pagination repeated cursor")
            }
            val page = githubPage(next)
            pages++
            val got = (Json.parseToJsonElement(page.body) as JsonArray).map { entry ->
                ((entry as JsonObject)["actor"] as? JsonObject)?.get("login")?.jsonPrimitive?.content ?: "a deleted account"
            }
            actors += got
            next = page.nextPath
        }
        if (actors.isEmpty()) return listOf("nobody GitHub recorded")
        return actors.filter { it !in trusted }.distinct()
    }

    companion object {
        private const val MAIN = "main"
        private const val SHORT = 9
        private const val PAGE = 100
        private const val MAX_PAGES = 10
        private const val BRANCH_TTL_MS = 5 * 60_000L
        private val LINK_NEXT = Regex("""<([^>]+)>\s*;\s*rel="next"""")
        private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

        fun withPages(
            trusted: Set<String>,
            repoUrl: String,
            git: (List<String>) -> Pair<Int, String>,
            githubPage: (String) -> GithubPage,
        ): Trust = Trust(trusted, repoUrl, git, GithubPageClient(githubPage))

        internal fun nextPagePath(linkHeader: String?): String? {
            if (linkHeader.isNullOrBlank()) return null
            val target = LINK_NEXT.find(linkHeader)?.groupValues?.get(1) ?: return null
            val uri = runCatching { URI(target) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || !uri.host.equals("api.github.com", ignoreCase = true)) {
                error("unexpected GitHub pagination link host: ${uri.host}")
            }
            val path = uri.rawPath?.takeIf { it.startsWith("/") } ?: return null
            return if (uri.rawQuery != null) "$path?${uri.rawQuery}" else path
        }

        /** GitHub's REST API with cursor pagination (`Link: rel="next"`), authenticated by [token] when given. */
        fun githubApiPage(token: String?): (String) -> GithubPage = { path ->
            val request = HttpRequest.newBuilder(URI("https://api.github.com$path"))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                .GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) { "GitHub answered ${response.statusCode()} for $path: ${response.body().take(200)}" }
            GithubPage(response.body(), nextPagePath(response.headers().firstValue("Link").orElse(null)))
        }

        /** GitHub's REST API, authenticated by [token] when one is given; an unauthenticated client has 60 calls an hour. */
        fun githubApi(token: String?): (String) -> String = { path -> githubApiPage(token)(path).body }
    }
}
