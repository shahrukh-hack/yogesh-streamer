package com.lagradost.cloudstream3.ui.sports

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.databinding.FragmentLiveSportsBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList
import com.lagradost.cloudstream3.ui.home.ParentItemAdapter
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class LiveSportsFragment : Fragment() {
    companion object {
        // High-performance In-Memory Stale-While-Revalidate (SWR) Cache keyed by provider name
        private val cachedProviderRows = ConcurrentHashMap<String, List<ExpandableHomepageList>>()
        private var lastFetchTimestamp: Long = 0L
        private var lastLoadedProviderCount: Int = 0
        private const val CACHE_EXPIRY_MS = 5 * 60 * 1000L // 5 minutes freshness

        private fun getSortedCachedRows(): List<ExpandableHomepageList> {
            return sortSportsRowsStatic(cachedProviderRows.values.flatten())
        }

        private fun sortSportsRowsStatic(rows: List<ExpandableHomepageList>): List<ExpandableHomepageList> {
            return rows.sortedWith(
                compareByDescending<ExpandableHomepageList> { row ->
                    val title = row.list.name.lowercase()
                    when {
                        title.contains("live") || title.contains("🔴") -> 3
                        title.contains("cricket") || title.contains("match") -> 2
                        title.contains("sports") -> 1
                        else -> 0
                    }
                }.thenBy { it.list.name.lowercase() }
            )
        }
    }

    private var binding: FragmentLiveSportsBinding? = null
    private var sportsAdapter: ParentItemAdapter? = null
    private var fetchJob: Job? = null

    private val onPluginsLoadedListener: (Boolean) -> Unit = {
        activity?.runOnUiThread {
            if (!isAdded || binding == null) return@runOnUiThread
            val availableCount = getSportsProviders().size
            if (availableCount > lastLoadedProviderCount || cachedProviderRows.isEmpty()) {
                loadSportsContent(forceRefresh = false)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val layoutId = if (isLayout(TV)) R.layout.fragment_live_sports_tv else R.layout.fragment_live_sports
        val view = inflater.inflate(layoutId, container, false)
        binding = FragmentLiveSportsBinding.bind(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        sportsAdapter = ParentItemAdapter(
            id = 0,
            clickCallback = { callback: SearchClickCallback ->
                if (callback.action == SEARCH_ACTION_LOAD) {
                    AppContextUtils.loadSearchResult(callback.card, START_ACTION_RESUME_LATEST)
                }
            },
            moreInfoClickCallback = { _ -> },
            expandCallback = null
        )

        binding?.sportsMasterRecycler?.apply {
            adapter = sportsAdapter
            setHasFixedSize(true)
            itemAnimator = null // Remove blink/flicker on progressive row appends
        }

        binding?.sportsRefreshBtt?.setOnClickListener {
            loadSportsContent(forceRefresh = true)
        }

        // Automatically refresh when background plugins finish loading so users never need to click Refresh
        afterPluginsLoadedEvent += onPluginsLoadedListener

        val cachedRows = getSortedCachedRows()
        val currentProviderCount = getSportsProviders().size

        // Instant 0ms Render from SWR Cache if available
        if (cachedRows.isNotEmpty()) {
            sportsAdapter?.submitList(cachedRows)
            binding?.sportsLoading?.isVisible = false
            binding?.sportsEmptyState?.isVisible = false

            // Background revalidation if stale OR if more sports providers finished loading since last fetch
            if (System.currentTimeMillis() - lastFetchTimestamp > CACHE_EXPIRY_MS ||
                currentProviderCount > lastLoadedProviderCount
            ) {
                loadSportsContent(forceRefresh = false)
            }
        } else {
            loadSportsContent(forceRefresh = true)
        }
    }

    private fun getSportsProviders(): List<MainAPI> {
        return allProviders.filter { api ->
            if (!api.hasMainPage) return@filter false
            val name = api.name.lowercase()
            name.contains("cric") || name.contains("sport") ||
                name.contains("sktech") || name.contains("jio") ||
                name.contains("daddy") || name.contains("elite") ||
                name.contains("publicsports") || name.contains("fancode") ||
                name.contains("iptv") || api.supportedTypes.contains(TvType.Live)
        }
    }

    private fun loadSportsContent(forceRefresh: Boolean = false) {
        fetchJob?.cancel()

        if (forceRefresh || cachedProviderRows.isEmpty()) {
            binding?.sportsLoading?.isVisible = true
            binding?.sportsEmptyState?.isVisible = false
        }

        fetchJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val sportsProviders = getSportsProviders()
                lastLoadedProviderCount = sportsProviders.size

                if (sportsProviders.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        binding?.sportsLoading?.isVisible = false
                        if (cachedProviderRows.isEmpty()) {
                            binding?.sportsEmptyState?.isVisible = true
                        }
                    }
                    return@launch
                }

                // Race-free per-provider row map
                val sessionRows = ConcurrentHashMap<String, List<ExpandableHomepageList>>()
                if (!forceRefresh) {
                    sessionRows.putAll(cachedProviderRows)
                }

                // Progressive Parallel Execution: Each provider updates the UI immediately upon completion
                val jobs = sportsProviders.map { provider ->
                    launch(Dispatchers.IO) {
                        try {
                            // 7s per-provider timeout guard: fast providers still render in ~300ms progressively
                            // while slower sports servers (Cricify, SKTech, IPTV redirects) have time to complete
                            withTimeoutOrNull(7000L) {
                                val repo = APIRepository(provider)
                                val data = repo.getMainPage(1, null)
                                if (data is Resource.Success) {
                                    val newRows = mutableListOf<ExpandableHomepageList>()
                                    data.value.forEach { home ->
                                        home?.items?.forEach { list ->
                                            if (list.list.isNotEmpty()) {
                                                newRows.add(
                                                    ExpandableHomepageList(
                                                        list.copy(
                                                            name = "${provider.name} - ${list.name}",
                                                            list = CopyOnWriteArrayList(list.list)
                                                        ),
                                                        currentPage = 1,
                                                        hasNext = home.hasNext
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    if (newRows.isNotEmpty()) {
                                        sessionRows[provider.name] = newRows
                                        cachedProviderRows[provider.name] = newRows
                                        val sortedSnapshot = sortSportsRowsStatic(sessionRows.values.flatten())

                                        // Progressive instant dispatch to UI
                                        withContext(Dispatchers.Main) {
                                            binding?.sportsLoading?.isVisible = false
                                            binding?.sportsEmptyState?.isVisible = false
                                            sportsAdapter?.submitList(sortedSnapshot)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            logError(e)
                        }
                    }
                }

                // Wait for all progressive jobs to conclude
                jobs.forEach { it.join() }

                if (forceRefresh && sessionRows.isNotEmpty()) {
                    cachedProviderRows.clear()
                    cachedProviderRows.putAll(sessionRows)
                }

                val finalSorted = sortSportsRowsStatic(sessionRows.values.flatten())
                if (finalSorted.isNotEmpty()) {
                    lastFetchTimestamp = System.currentTimeMillis()
                }

                withContext(Dispatchers.Main) {
                    binding?.sportsLoading?.isVisible = false
                    if (finalSorted.isEmpty()) {
                        binding?.sportsEmptyState?.isVisible = true
                    } else {
                        binding?.sportsEmptyState?.isVisible = false
                        sportsAdapter?.submitList(finalSorted)
                    }
                }
            } catch (e: Exception) {
                logError(e)
                withContext(Dispatchers.Main) {
                    binding?.sportsLoading?.isVisible = false
                    if (cachedProviderRows.isEmpty()) {
                        binding?.sportsEmptyState?.isVisible = true
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        afterPluginsLoadedEvent -= onPluginsLoadedListener
        fetchJob?.cancel()
        binding = null
        sportsAdapter = null
        super.onDestroyView()
    }
}
