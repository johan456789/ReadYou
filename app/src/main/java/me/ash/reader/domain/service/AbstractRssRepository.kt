package me.ash.reader.domain.service

import timber.log.Timber
import androidx.paging.PagingSource
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.rometools.rome.feed.synd.SyndFeed
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.article.ArchivedArticle
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.article.ArticleWithFeed
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.model.group.GroupWithFeed
import me.ash.reader.domain.model.insights.ReadingEventContext
import me.ash.reader.domain.repository.ArticleDao
import me.ash.reader.domain.repository.FeedDao
import me.ash.reader.domain.repository.GroupDao
import me.ash.reader.domain.repository.InsightsDao
import me.ash.reader.infrastructure.android.NotificationHelper
import me.ash.reader.infrastructure.preference.KeepArchivedPreference
import me.ash.reader.infrastructure.preference.SyncIntervalPreference
import me.ash.reader.infrastructure.rss.RssHelper
import me.ash.reader.ui.ext.decodeHTML
import me.ash.reader.ui.ext.spacerDollar

abstract class AbstractRssRepository(
    private val articleDao: ArticleDao,
    private val groupDao: GroupDao,
    private val feedDao: FeedDao,
    private val workManager: WorkManager,
    private val rssHelper: RssHelper,
    private val notificationHelper: NotificationHelper,
    private val dispatcherIO: CoroutineDispatcher,
    private val dispatcherDefault: CoroutineDispatcher,
    private val accountService: AccountService,
    private val insightsRecorder: ReadingInsightsRecorder,
    private val insightsDao: InsightsDao,
) {

    open val importSubscription: Boolean = true
    open val addSubscription: Boolean = true
    open val moveSubscription: Boolean = true
    open val deleteSubscription: Boolean = true
    open val updateSubscription: Boolean = true
    open val syncAfterSubscribe: Boolean = true

    open suspend fun validCredentials(account: Account) {}

    open suspend fun clearAuthorization() {}

    open suspend fun repairAccountData(accountId: Int) {}

    open suspend fun subscribe(
        feedLink: String,
        searchedFeed: SyndFeed,
        groupId: String,
        isNotification: Boolean,
        isFullContent: Boolean,
        isBrowser: Boolean,
    ): String {
        val accountId = accountService.getCurrentAccountId()
        val feed =
            Feed(
                id = accountId.spacerDollar(UUID.randomUUID().toString()),
                name = searchedFeed.title.decodeHTML()!!,
                url = feedLink,
                groupId = groupId,
                accountId = accountId,
                icon = searchedFeed.icon?.link,
                isBrowser = isBrowser,
                isNotification = isNotification,
                isFullContent = isFullContent,
            )
        val articles =
            searchedFeed.entries.map { rssHelper.buildArticleFromSyndEntry(feed, accountId, it) }
        feedDao.insert(feed)
        articleDao.insertList(articles.map { it.copy(feedId = feed.id) })
        return feed.id
    }

    open suspend fun addGroup(destFeed: Feed?, newGroupName: String): String {
        accountService.getCurrentAccountId().let { accountId ->
            return accountId.spacerDollar(UUID.randomUUID().toString()).also {
                groupDao.insert(Group(id = it, name = newGroupName, accountId = accountId))
            }
        }
    }

    abstract suspend fun sync(
        accountId: Int,
        feedId: String?,
        groupId: String?,
        excludedReadStateIds: Set<String> = emptySet(),
    ): ListenableWorker.Result

    open suspend fun markAsRead(
        groupId: String?,
        feedId: String?,
        articleId: String?,
        before: Date?,
        markRead: Boolean,
    ): Set<String> {
        val accountId = accountService.getCurrentAccountId()
        val affectedIds =
            when {
                groupId != null -> {
                    articleDao
                        .queryMetadataByGroupIdWhenIsUnread(
                            accountId = accountId,
                            groupId = groupId,
                            isRead = !markRead,
                            before = before ?: Date(Long.MAX_VALUE),
                        )
                        .map { it.id }
                }

                feedId != null -> {
                    articleDao
                        .queryMetadataByFeedId(
                            accountId = accountId,
                            feedId = feedId,
                            isRead = !markRead,
                            before = before ?: Date(Long.MAX_VALUE),
                        )
                        .map { it.id }
                }

                articleId != null -> listOf(articleId)

                else -> {
                    articleDao
                        .queryMetadataAll(
                            accountId = accountId,
                            isRead = !markRead,
                            before = before ?: Date(Long.MAX_VALUE),
                        )
                        .map { it.id }
                }
            }.toSet()
        when {
            groupId != null -> {
                articleDao.markAllAsReadByGroupId(
                    accountId = accountId,
                    groupId = groupId,
                    isRead = markRead,
                    before = before ?: Date(Long.MAX_VALUE),
                )
            }

            feedId != null -> {
                articleDao.markAllAsReadByFeedId(
                    accountId = accountId,
                    feedId = feedId,
                    isRead = markRead,
                    before = before ?: Date(Long.MAX_VALUE),
                )
            }

            articleId != null -> {
                articleDao.markAsReadByArticleId(accountId, articleId, isRead = markRead)
            }

            else -> {
                articleDao.markAllAsRead(accountId, isRead = markRead, before ?: Date(Long.MAX_VALUE))
            }
        }
        // Reading insights: bulk marks are batch-level evidence (feed priors
        // only) — logged once per affected feed. Single marks are per-article
        // events. The deferred-diff commit path (batchMarkAsRead) does NOT log:
        // it cannot tell user intent (swipe vs auto-read vs replay), so intent
        // is captured at the UI sites instead.
        //
        // Everything here is best-effort and failure-isolated: insights must
        // never make a user mark fail, and the caller's server sync must
        // always run (an exception escaping here desyncs Fever/GReader).
        if (markRead && affectedIds.isNotEmpty() && articleId == null) {
            runCatching {
                when {
                    // Single-feed scope: no lookup needed, one event.
                    feedId != null -> insightsRecorder.onMarkReadBulk(
                        scope = ReadingEventContext.MARK_SCOPE_FEED,
                        feedId = feedId,
                        groupId = null,
                        affectedCount = affectedIds.size,
                    )
                    else -> {
                        val scope =
                            if (groupId != null) ReadingEventContext.MARK_SCOPE_GROUP
                            else ReadingEventContext.MARK_SCOPE_ALL
                        // Chunked: SQLite caps IN-clause parameters (999 on
                        // older Android), and mark-all can touch thousands.
                        val feedCounts = HashMap<String, Int>()
                        for (chunk in affectedIds.chunked(500)) {
                            val refs =
                                try {
                                    insightsDao.queryFeedIdsForArticles(chunk)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                            refs?.forEach { feedCounts.merge(it.feedId, 1, Int::plus) }
                        }
                        for ((perFeedId, count) in feedCounts) {
                            insightsRecorder.onMarkReadBulk(
                                scope = scope,
                                feedId = perFeedId,
                                groupId = groupId,
                                affectedCount = count,
                            )
                        }
                    }
                }
            }
        }
        if (markRead && articleId != null) {
            runCatching {
                insightsRecorder.onMarkReadSingle(
                    articleId = articleId,
                    feedId = feedId,
                    source = 0, // repository cannot know the surface; training treats as unknown
                )
            }
        }
        return affectedIds
    }

    open suspend fun batchMarkAsRead(articleIds: Set<String>, markRead: Boolean) {
        val accountId = accountService.getCurrentAccountId()
        articleIds
            .takeIf { it.isNotEmpty() }
            ?.chunked(500)
            ?.forEachIndexed { index, it ->
                articleDao.markAsReadByIdSet(accountId, it.toSet(), markRead)
            }
        // No insight logging here: this path serves deferred diff commits, the
        // auto-read-on-open, and op replays — none carry user intent. Mark
        // intent is recorded at the UI sites that produce it.
    }

    open suspend fun syncReadStatus(articleIds: Set<String>, markRead: Boolean): Set<String> {
        /* no-op */
        return emptySet()
    }

    open suspend fun markAsStarred(articleId: String, isStarred: Boolean) {
        val accountId = accountService.getCurrentAccountId()
        articleDao.markAsStarredByArticleId(accountId, articleId, isStarred)
        insightsRecorder.onToggleStarred(articleId = articleId, feedId = null, isStarred = isStarred)
    }

    suspend fun clearKeepArchivedArticles(): List<Article> {
        val accountId = accountService.getCurrentAccountId()
        val currentAccount = accountService.getCurrentAccount()
        val keepArchived = currentAccount.keepArchived
        if (keepArchived != KeepArchivedPreference.Always) {
            val archivedArticles =
                articleDao.queryArchivedArticleBefore(
                    accountId,
                    Date(System.currentTimeMillis() - keepArchived.value),
                )
            articleDao.delete(*archivedArticles.toTypedArray())
            return archivedArticles.also {
                feedDao.insertArchivedArticles(
                    it.map { ArchivedArticle(feedId = it.feedId, link = it.link) }
                )
            }
        }
        return emptyList()
    }

    fun cancelSync() {
        SyncWorker.cancelPeriodicWork(workManager)
        SyncWorker.cancelOneTimeWork(workManager)
    }

    open fun doSyncOneTime(
        accountId: Int = accountService.getCurrentAccountId(),
        feedId: String? = null,
        groupId: String? = null,
    ) {
        SyncWorker.enqueueOneTimeWork(
            workManager,
            workDataOf("accountId" to accountId, "feedId" to feedId, "groupId" to groupId),
        )
    }

    fun syncFeedAsync(feedId: String) {
        val inputData =
            workDataOf(
                "accountId" to accountService.getCurrentAccountId(),
                "feedId" to feedId,
            )
        SyncWorker.enqueueOneTimeWorkForFeed(workManager, inputData, feedId)
    }

    fun initSync() {
        accountService.getCurrentAccount().let {
            val syncOnStart = it.syncOnStart.value
            if (syncOnStart) {
                doSyncOneTime(it.id!!)
            }
            if (it.syncInterval.value != SyncIntervalPreference.Manually.value) {
                SyncWorker.enqueuePeriodicWork(account = it, workManager = workManager)
                WidgetUpdateWorker.enqueuePeriodicWork(
                    workManager = workManager,
                    syncInterval = it.syncInterval,
                    syncOnlyWhenCharging = it.syncOnlyWhenCharging,
                    syncOnlyOnWiFi = it.syncOnlyOnWiFi,
                )
            } else {
                SyncWorker.cancelPeriodicWork(workManager)
                WidgetUpdateWorker.cancelPeriodicWork(workManager)
            }
        }
    }

    fun pullGroups(): Flow<MutableList<Group>> =
        groupDao.queryAllGroup(accountService.getCurrentAccountId()).flowOn(dispatcherIO)

    fun pullFeeds(): Flow<MutableList<GroupWithFeed>> =
        groupDao
            .queryAllGroupWithFeedAsFlow(accountService.getCurrentAccountId())
            .flowOn(dispatcherIO)

    fun pullTopPicks(
        groupId: String?,
        feedId: String?,
        searchContent: String? = null,
    ): PagingSource<Int, ArticleWithFeed> =
        articleDao.queryArticleWithFeedWhenIsTopPicks(
            accountId = accountService.getCurrentAccountId(),
            groupId = groupId,
            feedId = feedId,
            text = searchContent,
        )

    fun pullImportantTopPicks(): Flow<Map<String, Int>> =
        articleDao
            .queryImportantCountWhenIsTopPicks(accountService.getCurrentAccountId())
            .flowOn(dispatcherIO)

    fun pullArticles(
        groupId: String?,
        feedId: String?,
        isStarred: Boolean,
        isUnread: Boolean,
        sortAscending: Boolean = false,
    ): PagingSource<Int, ArticleWithFeed> {
        val accountId = accountService.getCurrentAccountId()
        Timber.tag("RLog").i(
            "pullArticles: accountId: ${accountId}, groupId: ${groupId}, feedId: ${feedId}, isStarred: ${isStarred}, isUnread: ${isUnread}",
        )
        return when {
            groupId != null ->
                when {
                    isStarred ->
                        articleDao.queryArticleWithFeedByGroupIdWhenIsStarred(
                            accountId,
                            groupId,
                            true,
                        )

                    isUnread ->
                        articleDao.queryArticleWithFeedByGroupIdWhenIsUnread(
                            accountId,
                            groupId,
                            isRead = false,
                            sortAscending = sortAscending,
                        )

                    else -> articleDao.queryArticleWithFeedByGroupIdWhenIsAll(accountId, groupId)
                }

            feedId != null ->
                when {
                    isStarred ->
                        articleDao.queryArticleWithFeedByFeedIdWhenIsStarred(
                            accountId,
                            feedId,
                            true,
                        )

                    isUnread ->
                        articleDao.queryArticleWithFeedByFeedIdWhenIsUnread(
                            accountId,
                            feedId,
                            isRead = false,
                            sortAscending = sortAscending,
                        )

                    else -> articleDao.queryArticleWithFeedByFeedIdWhenIsAll(accountId, feedId)
                }

            else ->
                when {
                    isStarred -> articleDao.queryArticleWithFeedWhenIsStarred(accountId, true)
                    isUnread ->
                        articleDao.queryArticleWithFeedWhenIsUnread(
                            accountId,
                            isRead = false,
                            sortAscending = sortAscending,
                        )

                    else -> articleDao.queryArticleWithFeedWhenIsAll(accountId)
                }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun pullImportant(isStarred: Boolean, isUnread: Boolean): Flow<Map<String, Int>> {
        val accountId = accountService.getCurrentAccountId()
        Timber.tag("RLog").i(
            "pullImportant: accountId: ${accountId}, isStarred: ${isStarred}, isUnread: ${isUnread}",
        )
        return when {
            isStarred -> articleDao.queryImportantCountWhenIsStarred(accountId, true)
            isUnread -> articleDao.queryImportantCountWhenIsUnread(accountId, isRead = false)
            else -> articleDao.queryImportantCountWhenIsAll(accountId)
        }
    }

    suspend fun findFeedById(id: String): Feed? = feedDao.queryById(id)

    suspend fun findGroupById(id: String): Group? = groupDao.queryById(id)

    suspend fun findArticleById(id: String): ArticleWithFeed? = articleDao.queryById(id)

    suspend fun isFeedExist(url: String): Boolean =
        feedDao.queryByLink(accountService.getCurrentAccountId(), url).isNotEmpty()

    suspend fun queryAllGroupWithFeeds(): List<GroupWithFeed> =
        groupDao.queryAllGroupWithFeed(accountService.getCurrentAccountId())

    open suspend fun renameGroup(group: Group) {
        groupDao.update(group)
    }

    open suspend fun renameFeed(feed: Feed) {
        updateFeed(feed)
    }

    open suspend fun moveFeed(originGroupId: String, feed: Feed) {
        updateFeed(feed)
    }

    open suspend fun changeFeedUrl(feed: Feed) {
        updateFeed(feed)
    }

    internal suspend fun updateFeed(feed: Feed) {
        feedDao.update(feed)
    }

    open suspend fun deleteGroup(group: Group, onlyDeleteNoStarred: Boolean? = false) {
        val accountId = accountService.getCurrentAccountId()
        if (
            onlyDeleteNoStarred == true &&
                articleDao.countByGroupIdWhenIsStarred(accountId, group.id, true) > 0
        ) {
            return
        }
        deleteArticles(group = group, includeStarred = true)
        feedDao.deleteByGroupId(accountId, group.id)
        groupDao.delete(group)
    }

    open suspend fun deleteFeed(feed: Feed, onlyDeleteNoStarred: Boolean? = false) {
        if (
            onlyDeleteNoStarred == true &&
                articleDao.countByFeedIdWhenIsStarred(
                    accountService.getCurrentAccountId(),
                    feed.id,
                    true,
                ) > 0
        ) {
            return
        }
        deleteArticles(feed = feed, includeStarred = true)
        feedDao.delete(feed)
    }

    suspend fun deleteArticles(
        group: Group? = null,
        feed: Feed? = null,
        includeStarred: Boolean = false,
    ) {
        when {
            group != null ->
                articleDao.deleteByGroupId(
                    accountService.getCurrentAccountId(),
                    group.id,
                    includeStarred,
                )

            feed != null ->
                articleDao.deleteByFeedId(
                    accountService.getCurrentAccountId(),
                    feed.id,
                    includeStarred,
                )
        }
    }

    suspend fun deleteAccountArticles(accountId: Int) {
        articleDao.deleteByAccountId(accountId)
    }

    suspend fun groupParseFullContent(group: Group, isFullContent: Boolean) {
        feedDao.updateIsFullContentByGroupId(
            accountService.getCurrentAccountId(),
            group.id,
            isFullContent,
        )
    }

    suspend fun groupOpenInBrowser(group: Group, isBrowser: Boolean) {
        feedDao.updateIsBrowserByGroupId(accountService.getCurrentAccountId(), group.id, isBrowser)
    }

    suspend fun groupAllowNotification(group: Group, isNotification: Boolean) {
        feedDao.updateIsNotificationByGroupId(
            accountService.getCurrentAccountId(),
            group.id,
            isNotification,
        )
    }

    suspend fun groupMoveToTargetGroup(group: Group, targetGroup: Group) {
        feedDao.updateTargetGroupIdByGroupId(
            accountService.getCurrentAccountId(),
            group.id,
            targetGroup.id,
        )
    }

    fun searchArticles(
        content: String,
        groupId: String?,
        feedId: String?,
        isStarred: Boolean,
        isUnread: Boolean,
        sortAscending: Boolean = false,
    ): PagingSource<Int, ArticleWithFeed> {
        val accountId = accountService.getCurrentAccountId()
        Timber.tag("RLog").i(
            "searchArticles: content: ${content}, accountId: ${accountId}, groupId: ${groupId}, feedId: ${feedId}, isStarred: ${isStarred}, isUnread: ${isUnread}",
        )
        return when {
            groupId != null ->
                when {
                    isStarred ->
                        articleDao.searchArticleByGroupIdWhenIsStarred(
                            accountId,
                            content,
                            groupId,
                            true,
                        )

                    isUnread ->
                        articleDao.searchArticleByGroupIdWhenIsUnread(
                            accountId,
                            content,
                            groupId,
                            isRead = false,
                            sortAscending,
                        )

                    else -> articleDao.searchArticleByGroupIdWhenAll(accountId, content, groupId)
                }

            feedId != null ->
                when {
                    isStarred ->
                        articleDao.searchArticleByFeedIdWhenIsStarred(
                            accountId,
                            content,
                            feedId,
                            true,
                        )

                    isUnread ->
                        articleDao.searchArticleByFeedIdWhenIsUnread(
                            accountId,
                            content,
                            feedId,
                            isRead = false,
                            sortAscending,
                        )

                    else -> articleDao.searchArticleByFeedIdWhenAll(accountId, content, feedId)
                }

            else ->
                when {
                    isStarred -> articleDao.searchArticleWhenIsStarred(accountId, content, true)
                    isUnread ->
                        articleDao.searchArticleWhenIsUnread(
                            accountId,
                            content,
                            isRead = false,
                            sortAscending,
                        )

                    else -> articleDao.searchArticleWhenAll(accountId, content)
                }
        }
    }

    suspend fun queryUnreadFullContentArticles() =
        articleDao.queryUnreadFullContentArticles(accountService.getCurrentAccountId())
}
