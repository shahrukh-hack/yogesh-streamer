package com.lagradost.cloudstream3.ui.sports

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LiveIndianTvProvider
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.YouTubeProvider
import com.lagradost.cloudstream3.databinding.FragmentLiveSportsBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeFragment.Companion.loadHomepageList
import com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList
import com.lagradost.cloudstream3.ui.home.ParentItemAdapter
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.setRecycledViewPool
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class LiveSportsFragment : Fragment() {

    private enum class LiveFilter {
        SPORTS,
        INDIAN_TV,
        GUJARATI,
        JIOTV,
        ALL
    }

    companion object {
        // High-performance In-Memory Stale-While-Revalidate (SWR) Cache keyed by provider name
        private val cachedProviderRows = ConcurrentHashMap<String, List<ExpandableHomepageList>>()
        private var lastFetchTimestamp: Long = 0L
        private var lastLoadedProviderCount: Int = 0
        private const val CACHE_EXPIRY_MS = 5 * 60 * 1000L // 5 minutes freshness
        private const val BACK_CALLBACK_ID = "live_sports_tv_back"

        private val GUJARATI_KEYWORDS = listOf(
            "gujarat", "asmita", "sandesh", "vtv", "gstv", "gs tv",
            "girnar", "tv9 guj", "news18 guj", "zee 24 kalak", "mantavya"
        )

        private val SPORTS_KEYWORDS = listOf(
            "sport", "cricket", "match", "ipl", "t20", "odi", "test", "fancode",
            "cricify", "sktech", "elite", "publicsports", "live event", "🔴", "football", "soccer"
        )

        private val EXCLUDED_PROVIDER_KEYWORDS = listOf(
            "youtube", "smarttube", "allott", "castle", "cinestream", "streamplay",
            "moviebox", "bollyflix", "hdhub", "vegamovies", "uhdmovies",
            "moviesdrive", "moviesmod", "netmirror", "desiserials", "desicinemas",
            "einthusan", "animedekho", "toonstream"
        )

        private fun sortRows(
            rows: List<ExpandableHomepageList>,
            inIndia: Boolean
        ): List<ExpandableHomepageList> {
            return rows.sortedWith(
                compareByDescending<ExpandableHomepageList> { row ->
                    val title = row.list.name.lowercase()
                    val isJio = title.startsWith("jiotv")
                    val isGlobalFta = title.startsWith("indian live tv")
                    when {
                        // In India, prioritize live matches + JioTV; outside India prioritize global working feeds first
                        !inIndia && isJio -> -1
                        title.contains("🔴") || title.contains("live event") || title.contains("cricket") -> 4
                        title.contains("live") && !isGlobalFta -> 3
                        title.contains("sports") || title.contains("match") -> 2
                        isGlobalFta && !inIndia -> 2
                        isJio && inIndia -> 2
                        else -> 0
                    }
                }.thenBy { it.list.name.lowercase() }
            )
        }
    }

    private var binding: FragmentLiveSportsBinding? = null
    private var sportsAdapter: ParentItemAdapter? = null
    private var fetchJob: Job? = null
    private var activeFilter: LiveFilter = LiveFilter.SPORTS
    private var searchQuery: String = ""

    private val onPluginsLoadedListener: (Boolean) -> Unit = {
        activity?.runOnUiThread {
            if (!isAdded || binding == null) return@runOnUiThread
            val availableCount = getLiveProviders().size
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

        // Ensure the built-in global Free-to-Air Indian Live TV provider is always registered
        LiveIndianTvProvider.ensureRegistered()

        sportsAdapter = ParentItemAdapter(
            id = 0,
            clickCallback = { callback: SearchClickCallback ->
                if (callback.action == SEARCH_ACTION_LOAD) {
                    AppContextUtils.loadSearchResult(callback.card, START_ACTION_RESUME_LATEST)
                }
            },
            moreInfoClickCallback = { expand ->
                activity?.loadHomepageList(expand, dismissCallback = {})
            },
            expandCallback = null
        )

        binding?.sportsMasterRecycler?.apply {
            setRecycledViewPool(ParentItemAdapter.sharedPool)
            adapter = sportsAdapter
            setHasFixedSize(true)
            itemAnimator = null // Remove blink/flicker on progressive row appends
        }

        binding?.sportsRefreshBtt?.setOnClickListener {
            loadSportsContent(forceRefresh = true)
        }

        setupChips()
        setupSearch()
        setupTvNavigation()

        // Automatically refresh when background plugins finish loading so users never need to click Refresh
        afterPluginsLoadedEvent += onPluginsLoadedListener

        val currentProviderCount = getLiveProviders().size

        // Instant 0ms Render from SWR Cache if available
        if (cachedProviderRows.isNotEmpty()) {
            applyFilterAndRender()
            binding?.sportsLoading?.isVisible = false

            // Background revalidation if stale OR if more live providers finished loading since last fetch
            if (System.currentTimeMillis() - lastFetchTimestamp > CACHE_EXPIRY_MS ||
                currentProviderCount > lastLoadedProviderCount
            ) {
                loadSportsContent(forceRefresh = false)
            }
        } else {
            loadSportsContent(forceRefresh = true)
        }
    }

    override fun onResume() {
        super.onResume()
        resetTvRailFocus()
    }

    private fun resetTvRailFocus() {
        if (!isLayout(TV or EMULATOR)) return
        val rail = activity?.findViewById<View>(R.id.nav_rail_view) ?: return
        rail.nextFocusRightId = View.NO_ID
        for (focusView in arrayOf(
            R.id.navigation_downloads,
            R.id.navigation_home,
            R.id.navigation_search,
            R.id.navigation_sports,
            R.id.navigation_youtube,
            R.id.navigation_library,
            R.id.navigation_settings,
        )) {
            rail.findViewById<View>(focusView)?.nextFocusRightId = View.NO_ID
        }
    }

    private fun setupTvNavigation() {
        if (!isLayout(TV)) return
        activity?.attachBackPressedCallback(BACK_CALLBACK_ID) {
            val currentFocus = activity?.currentFocus
            val rail = activity?.findViewById<View>(R.id.nav_rail_view)
            val isInRail = currentFocus != null && rail != null && isDescendantOf(currentFocus, rail)
            if (isInRail) {
                runDefault()
            } else {
                activity?.findViewById<View>(R.id.navigation_sports)?.requestFocus()
                    ?: runDefault()
            }
        }
    }

    private fun isDescendantOf(child: View, ancestor: View): Boolean {
        var p = child.parent
        while (p is View) {
            if (p == ancestor) return true
            p = p.parent
        }
        return false
    }

    private fun setupChips() {
        binding?.sportsChipGroup?.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            activeFilter = when (checkedId) {
                R.id.chip_live_sports -> LiveFilter.SPORTS
                R.id.chip_live_indian_tv -> LiveFilter.INDIAN_TV
                R.id.chip_live_gujarati -> LiveFilter.GUJARATI
                R.id.chip_live_jiotv -> LiveFilter.JIOTV
                R.id.chip_live_all -> LiveFilter.ALL
                else -> LiveFilter.SPORTS
            }
            applyFilterAndRender()
        }
    }

    private fun setupSearch() {
        binding?.sportsSearchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchQuery = query?.trim().orEmpty()
                applyFilterAndRender()
                binding?.sportsSearchView?.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                searchQuery = newText?.trim().orEmpty()
                applyFilterAndRender()
                return true
            }
        })
    }

    private fun getLiveProviders(): List<MainAPI> {
        LiveIndianTvProvider.ensureRegistered()
        return allProviders.filter { api ->
            if (!api.hasMainPage) return@filter false
            if (api is YouTubeProvider) return@filter false
            if (api is LiveIndianTvProvider) return@filter true

            val name = api.name.lowercase()
            if (EXCLUDED_PROVIDER_KEYWORDS.any { name.contains(it) }) return@filter false

            name.contains("cric") || name.contains("sport") ||
                name.contains("sktech") || name.contains("jio") ||
                name.contains("daddy") || name.contains("elite") ||
                name.contains("publicsports") || name.contains("fancode") ||
                name.contains("iptv") || name.contains("tamilultra") ||
                name.contains("playztv") || api.supportedTypes.contains(TvType.Live)
        }.distinctBy { it.name }
    }

    private fun filterRows(allRows: List<ExpandableHomepageList>): List<ExpandableHomepageList> {
        val inIndia = LiveIndianTvProvider.isIndianUser()
        val query = searchQuery.trim().lowercase()

        // If user typed a search query, search across ALL loaded live channels & rows immediately
        if (query.isNotEmpty()) {
            val matchedRows = allRows.mapNotNull { row ->
                val rowMatches = row.list.name.lowercase().contains(query)
                val matchingItems = if (rowMatches) {
                    row.list.list
                } else {
                    row.list.list.filter { item ->
                        item.name.lowercase().contains(query)
                    }
                }
                if (matchingItems.isEmpty()) null
                else row.copy(
                    list = row.list.copy(list = CopyOnWriteArrayList(matchingItems))
                )
            }
            return sortRows(matchedRows, inIndia)
        }

        val filtered = when (activeFilter) {
            LiveFilter.SPORTS -> allRows.filter { row ->
                val title = row.list.name.lowercase()
                val isGlobalFtaNonSports = title.startsWith("indian live tv") && !title.contains("sports")
                val isJioNonSports = title.startsWith("jiotv") && SPORTS_KEYWORDS.none { title.contains(it) }
                !isGlobalFtaNonSports && !isJioNonSports
            }

            LiveFilter.INDIAN_TV -> allRows.filter { row ->
                val title = row.list.name.lowercase()
                title.startsWith("indian live tv") ||
                    title.contains("tamilultra") ||
                    title.contains("quickiptv")
            }

            LiveFilter.GUJARATI -> {
                allRows.mapNotNull { row ->
                    val title = row.list.name.lowercase()
                    if (GUJARATI_KEYWORDS.any { title.contains(it) }) {
                        row
                    } else {
                        val gujItems = row.list.list.filter { item ->
                            val itemName = item.name.lowercase()
                            GUJARATI_KEYWORDS.any { itemName.contains(it) }
                        }
                        if (gujItems.isEmpty()) null
                        else row.copy(
                            list = row.list.copy(list = CopyOnWriteArrayList(gujItems))
                        )
                    }
                }
            }

            LiveFilter.JIOTV -> allRows.filter { row ->
                row.list.name.lowercase().startsWith("jiotv")
            }

            LiveFilter.ALL -> allRows
        }

        return sortRows(filtered, inIndia)
    }

    private fun applyFilterAndRender(sourceMap: Map<String, List<ExpandableHomepageList>> = cachedProviderRows) {
        val b = binding ?: return
        val rows = filterRows(sourceMap.values.flatten())
        sportsAdapter?.submitList(rows)
        val isEmpty = rows.isEmpty() && !b.sportsLoading.isVisible
        b.sportsEmptyState.isVisible = isEmpty
        if (isEmpty) {
            when {
                searchQuery.isNotBlank() -> {
                    b.sportsEmptyTitle.text = "No channels matching \"$searchQuery\""
                    b.sportsEmptyDesc.text = "Try a shorter keyword like \"Star\", \"News\", \"Aaj Tak\", or \"Gujarati\"."
                }
                activeFilter == LiveFilter.JIOTV && !LiveIndianTvProvider.isIndianUser() -> {
                    b.sportsEmptyTitle.text = "JioTV Requires Indian IP / VPN"
                    b.sportsEmptyDesc.text = "JioTV streams are region-locked to India. Switch to 'Indian TV (Global)' or 'Gujarati' for 100% free worldwide channels!"
                }
                else -> {
                    b.sportsEmptyTitle.text = "No Live Channels Currently Available"
                    b.sportsEmptyDesc.text = "Try switching category chips (Sports, Indian TV, Gujarati, JioTV) or tap Refresh."
                }
            }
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
                val liveProviders = getLiveProviders()
                lastLoadedProviderCount = liveProviders.size

                if (liveProviders.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        binding?.sportsLoading?.isVisible = false
                        applyFilterAndRender()
                    }
                    return@launch
                }

                // Race-free per-provider row map
                val sessionRows = ConcurrentHashMap<String, List<ExpandableHomepageList>>()
                if (!forceRefresh) {
                    sessionRows.putAll(cachedProviderRows)
                }

                // Progressive Parallel Execution: Each provider updates the UI immediately upon completion
                val jobs = liveProviders.map { provider ->
                    launch(Dispatchers.IO) {
                        try {
                            // 7s per-provider timeout guard: fast providers render in ~300ms progressively
                            // while slower sports servers (Cricify, SKTech, IPTV redirects) have time to complete
                            withTimeoutOrNull(7000L) {
                                val repo = APIRepository(provider)
                                val data = repo.getMainPage(1, null)
                                if (data is Resource.Success) {
                                    val newRows = mutableListOf<ExpandableHomepageList>()
                                    data.value.forEach { home ->
                                        home?.items?.forEach { list ->
                                            if (list.list.isNotEmpty()) {
                                                val displayTitle = if (provider is LiveIndianTvProvider) {
                                                    "Indian Live TV - ${list.name}"
                                                } else {
                                                    "${provider.name} - ${list.name}"
                                                }
                                                newRows.add(
                                                    ExpandableHomepageList(
                                                        list.copy(
                                                            name = displayTitle,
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

                                        // Progressive instant dispatch to UI
                                        withContext(Dispatchers.Main) {
                                            if (!isAdded || binding == null) return@withContext
                                            binding?.sportsLoading?.isVisible = false
                                            applyFilterAndRender(sessionRows)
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

                if (sessionRows.isNotEmpty()) {
                    lastFetchTimestamp = System.currentTimeMillis()
                }

                withContext(Dispatchers.Main) {
                    if (!isAdded || binding == null) return@withContext
                    binding?.sportsLoading?.isVisible = false
                    applyFilterAndRender(sessionRows)
                }
            } catch (e: Exception) {
                logError(e)
                withContext(Dispatchers.Main) {
                    if (!isAdded || binding == null) return@withContext
                    binding?.sportsLoading?.isVisible = false
                    applyFilterAndRender()
                }
            }
        }
    }

    override fun onDestroyView() {
        activity?.detachBackPressedCallback(BACK_CALLBACK_ID)
        afterPluginsLoadedEvent -= onPluginsLoadedListener
        fetchJob?.cancel()
        binding = null
        sportsAdapter = null
        super.onDestroyView()
    }
}
