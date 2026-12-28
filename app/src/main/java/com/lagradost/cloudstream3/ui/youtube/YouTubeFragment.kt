package com.lagradost.cloudstream3.ui.youtube

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.appcompat.widget.SearchView
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.YouTubeProvider
import com.lagradost.cloudstream3.databinding.FragmentYoutubeBinding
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

class YouTubeFragment : Fragment() {
    companion object {
        private const val YOUTUBE_LAST_SEARCH_KEY = "youtube_last_search_query"
        private const val BACK_CALLBACK_ID = "youtube_tv_back"
        private val cachedYouTubeRows = CopyOnWriteArrayList<ExpandableHomepageList>()
        private var lastFetchTimestamp: Long = 0L
        private var loadedFromSmartTube: Boolean = false
        private const val CACHE_EXPIRY_MS = 10 * 60 * 1000L // 10 minutes
    }

    private var binding: FragmentYoutubeBinding? = null
    private var tubeAdapter: ParentItemAdapter? = null
    private var suggestionAdapter: YouTubeSuggestionAdapter? = null
    private var homeFetchJob: Job? = null
    private var suggestionJob: Job? = null
    private var searchJob: Job? = null
    private var suppressSuggestionsOnce: Boolean = false

    private class YouTubeSuggestionAdapter(
        private val onSelect: (String) -> Unit
    ) : RecyclerView.Adapter<YouTubeSuggestionAdapter.ViewHolder>() {
        private val items = mutableListOf<String>()

        fun submitSuggestions(newItems: List<String>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val text: TextView = view.findViewById(R.id.suggestion_text)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_youtube_suggestion, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val suggestion = items[position]
            holder.text.text = suggestion
            holder.itemView.setOnClickListener { onSelect(suggestion) }
        }

        override fun getItemCount(): Int = items.size
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val layoutId = if (isLayout(TV)) R.layout.fragment_youtube_tv else R.layout.fragment_youtube
        val view = inflater.inflate(layoutId, container, false)
        binding = FragmentYoutubeBinding.bind(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        tubeAdapter = ParentItemAdapter(
            id = 1,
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

        binding?.youtubeMasterRecycler?.apply {
            setRecycledViewPool(ParentItemAdapter.sharedPool)
            adapter = tubeAdapter
            setHasFixedSize(true)
            itemAnimator = null
        }

        if (isLayout(TV)) {
            activity?.attachBackPressedCallback(BACK_CALLBACK_ID) {
                val currentFocus = activity?.currentFocus
                val rail = activity?.findViewById<View>(R.id.nav_rail_view)
                var inRail = false
                var p = currentFocus?.parent
                while (p is View) {
                    if (p == rail) {
                        inRail = true
                        break
                    }
                    p = p.parent
                }
                if (inRail) {
                    runDefault()
                } else {
                    activity?.findViewById<View>(R.id.navigation_youtube)?.requestFocus()
                        ?: runDefault()
                }
            }
        }

        suggestionAdapter = YouTubeSuggestionAdapter { suggestion ->
            suppressSuggestionsOnce = true
            hideSuggestions()
            binding?.youtubeChipGroup?.clearCheck()
            binding?.youtubeSearchView?.setQuery(suggestion, false)
            binding?.youtubeSearchView?.clearFocus()
            searchYouTube(suggestion)
        }

        binding?.youtubeSuggestionsRecycler?.apply {
            adapter = suggestionAdapter
            itemAnimator = null
        }

        binding?.youtubeRefreshBtt?.setOnClickListener {
            suppressSuggestionsOnce = true
            hideSuggestions()
            binding?.youtubeSearchView?.setQuery("", false)
            binding?.youtubeSearchView?.clearFocus()
            binding?.chipYtAll?.isChecked = true
            loadYouTubeContent(forceRefresh = true)
        }

        binding?.smarttubeAppLaunchBtt?.setOnClickListener {
            launchSmartTubeApp()
        }

        binding?.youtubeSearchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                suggestionJob?.cancel()
                hideSuggestions()
                if (!query.isNullOrBlank()) {
                    binding?.youtubeChipGroup?.clearCheck()
                    searchYouTube(query.trim())
                    binding?.youtubeSearchView?.clearFocus()
                }
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                if (suppressSuggestionsOnce) {
                    suppressSuggestionsOnce = false
                    return true
                }
                suggestionJob?.cancel()
                val trimmed = newText?.trim().orEmpty()
                if (trimmed.isEmpty()) {
                    hideSuggestions()
                    binding?.chipYtAll?.isChecked = true
                    showCachedOrLoadHome()
                } else if (trimmed.length >= 2) {
                    suggestionJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        delay(220L)
                        val suggestions = YouTubeProvider.fetchSuggestions(trimmed, limit = 6)
                        withContext(Dispatchers.Main) {
                            val currentText = binding?.youtubeSearchView?.query?.toString()?.trim().orEmpty()
                            if (currentText == trimmed && suggestions.isNotEmpty()) {
                                suggestionAdapter?.submitSuggestions(suggestions)
                                binding?.youtubeSuggestionsRecycler?.isVisible = true
                            } else {
                                hideSuggestions()
                            }
                        }
                    }
                } else {
                    hideSuggestions()
                }
                return true
            }
        })

        // Category Filter Chips
        binding?.chipYtAll?.setOnClickListener {
            suppressSuggestionsOnce = true
            hideSuggestions()
            binding?.youtubeSearchView?.setQuery("", false)
            binding?.youtubeSearchView?.clearFocus()
            showCachedOrLoadHome()
        }
        binding?.chipYtMusic?.setOnClickListener {
            searchWithChip("Bollywood Hit Songs")
        }
        binding?.chipYtCricket?.setOnClickListener {
            searchWithChip("Cricket Highlights India")
        }
        binding?.chipYtTrailers?.setOnClickListener {
            searchWithChip("Cinema Official Trailer Hindi")
        }
        binding?.chipYtPodcasts?.setOnClickListener {
            searchWithChip("Hindi Podcasts Full Episode")
        }
        binding?.chipYtMovies?.setOnClickListener {
            searchWithChip("Full Hindi Dubbed Movies")
        }
        binding?.chipYtPunjabi?.setOnClickListener {
            searchWithChip("Punjabi Hit Songs")
        }
        binding?.chipYtComedy?.setOnClickListener {
            searchWithChip("Hindi Standup Comedy")
        }

        com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent += onPluginsLoadedListener
        showCachedOrLoadHome()
    }

    private fun hideSuggestions() {
        suggestionAdapter?.submitSuggestions(emptyList())
        binding?.youtubeSuggestionsRecycler?.isVisible = false
    }

    private fun showCachedOrLoadHome() {
        if (cachedYouTubeRows.isNotEmpty()) {
            tubeAdapter?.submitList(ArrayList(cachedYouTubeRows))
            binding?.youtubeLoading?.isVisible = false
            binding?.youtubeEmptyState?.isVisible = false
            if (System.currentTimeMillis() - lastFetchTimestamp > CACHE_EXPIRY_MS) {
                loadYouTubeContent(forceRefresh = false)
            }
        } else {
            loadYouTubeContent(forceRefresh = true)
        }
    }

    private fun searchWithChip(query: String) {
        suggestionJob?.cancel()
        suppressSuggestionsOnce = true
        hideSuggestions()
        binding?.youtubeSearchView?.setQuery(query, false)
        binding?.youtubeSearchView?.clearFocus()
        searchYouTube(query)
    }

    private val onPluginsLoadedListener: (Boolean) -> Unit = {
        activity?.runOnUiThread {
            if (!isAdded || binding == null) return@runOnUiThread
            val hasSmartTube = getSmartTubeProvider() != null
            if (hasSmartTube && !loadedFromSmartTube) {
                loadYouTubeContent(forceRefresh = true)
            }
        }
    }

    private fun getSmartTubeProvider() = APIHolder.allProviders.firstOrNull {
        it.name.contains("SmartTube", ignoreCase = true)
    }

    private fun getNativeYouTubeProvider(): YouTubeProvider {
        return APIHolder.allProviders.firstOrNull { it is YouTubeProvider } as? YouTubeProvider
            ?: YouTubeProvider().also {
                APIHolder.allProviders.add(it)
                APIHolder.addPluginMapping(it)
            }
    }

    private fun launchSmartTubeApp() {
        val context = context ?: return
        val packages = listOf(
            "com.teamsmart.videomanager.tv",
            "com.liskovsoft.videomanager",
            "com.google.android.youtube.tv",
            "com.google.android.youtube"
        )
        for (pkg in packages) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                startActivity(intent)
                return
            }
        }
        // If not installed, open SmartTube GitHub releases
        showToast("SmartTube not installed. Opening download page...", Toast.LENGTH_LONG)
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://smarttubeapp.github.io/"))
        startActivity(browserIntent)
    }

    private fun loadYouTubeContent(forceRefresh: Boolean = false) {
        homeFetchJob?.cancel()
        if (forceRefresh || cachedYouTubeRows.isEmpty()) {
            binding?.youtubeLoading?.isVisible = true
            binding?.youtubeEmptyState?.isVisible = false
        }

        homeFetchJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val smartTube = getSmartTubeProvider()
                val ytProvider = smartTube ?: getNativeYouTubeProvider()

                val rows = mutableListOf<ExpandableHomepageList>()

                val lastSearch = getKey<String>(YOUTUBE_LAST_SEARCH_KEY)
                if (!lastSearch.isNullOrBlank()) {
                    try {
                        val suggestedResults = (smartTube?.search(lastSearch)?.takeIf { it.isNotEmpty() }
                            ?: getNativeYouTubeProvider().search(lastSearch)).take(15)
                        if (suggestedResults.isNotEmpty()) {
                            rows.add(
                                ExpandableHomepageList(
                                    HomePageList(
                                        name = "Suggested for You (\"$lastSearch\")",
                                        list = CopyOnWriteArrayList(suggestedResults),
                                        isHorizontalImages = true
                                    ),
                                    currentPage = 1,
                                    hasNext = false
                                )
                            )
                        }
                    } catch (e: Exception) {
                        logError(e)
                    }
                }

                val repo = APIRepository(ytProvider)
                when (val data = repo.getMainPage(1, null)) {
                    is Resource.Success -> {
                        data.value.forEach { home ->
                            home?.items?.forEach { list ->
                                if (list.list.isNotEmpty()) {
                                    rows.add(
                                        ExpandableHomepageList(
                                            list.copy(
                                                name = list.name,
                                                list = CopyOnWriteArrayList(list.list)
                                            ),
                                            currentPage = 1,
                                            hasNext = home.hasNext
                                        )
                                    )
                                }
                            }
                        }
                    }
                    else -> Unit
                }

                if (rows.isNotEmpty()) {
                    loadedFromSmartTube = smartTube != null
                    cachedYouTubeRows.clear()
                    cachedYouTubeRows.addAll(rows)
                    lastFetchTimestamp = System.currentTimeMillis()
                }

                withContext(Dispatchers.Main) {
                    binding?.youtubeLoading?.isVisible = false
                    binding?.chipYtAll?.isChecked = true
                    if (rows.isEmpty() && cachedYouTubeRows.isEmpty()) {
                        binding?.youtubeEmptyState?.isVisible = true
                    } else {
                        binding?.youtubeEmptyState?.isVisible = false
                        tubeAdapter?.submitList(ArrayList(if (rows.isNotEmpty()) rows else cachedYouTubeRows))
                    }
                }
            } catch (e: Exception) {
                logError(e)
                withContext(Dispatchers.Main) {
                    binding?.youtubeLoading?.isVisible = false
                    binding?.youtubeEmptyState?.isVisible = cachedYouTubeRows.isEmpty()
                }
            }
        }
    }

    private fun searchYouTube(query: String) {
        searchJob?.cancel()
        setKey(YOUTUBE_LAST_SEARCH_KEY, query)
        binding?.youtubeLoading?.isVisible = true
        binding?.youtubeEmptyState?.isVisible = false

        searchJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Use SmartTube plugin directly first; fall back to native YouTubeProvider only if unavailable/empty
                val smartTube = getSmartTubeProvider()
                var results = try {
                    smartTube?.search(query).orEmpty()
                } catch (e: Exception) {
                    logError(e)
                    emptyList()
                }

                if (results.isEmpty()) {
                    results = getNativeYouTubeProvider().search(query)
                }

                val rows = if (results.isNotEmpty()) {
                    results.chunked(10).mapIndexed { index, chunk ->
                        val rowTitle = when (index) {
                            0 -> "Top Results for \"$query\""
                            1 -> "More Results for \"$query\""
                            else -> "Related Videos for \"$query\""
                        }
                        ExpandableHomepageList(
                            HomePageList(
                                name = rowTitle,
                                list = CopyOnWriteArrayList(chunk),
                                isHorizontalImages = true
                            ),
                            currentPage = 1,
                            hasNext = false
                        )
                    }
                } else emptyList()

                withContext(Dispatchers.Main) {
                    binding?.youtubeLoading?.isVisible = false
                    if (rows.isEmpty()) {
                        binding?.youtubeEmptyState?.isVisible = true
                        tubeAdapter?.submitList(emptyList())
                    } else {
                        binding?.youtubeEmptyState?.isVisible = false
                        tubeAdapter?.submitList(ArrayList(rows))
                    }
                }
            } catch (e: Exception) {
                logError(e)
                withContext(Dispatchers.Main) {
                    binding?.youtubeLoading?.isVisible = false
                    binding?.youtubeEmptyState?.isVisible = true
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isLayout(TV or EMULATOR)) {
            activity?.findViewById<View>(R.id.nav_rail_view)?.let { rail ->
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
        }
    }

    override fun onDestroyView() {
        activity?.detachBackPressedCallback(BACK_CALLBACK_ID)
        com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent -= onPluginsLoadedListener
        homeFetchJob?.cancel()
        suggestionJob?.cancel()
        searchJob?.cancel()
        binding = null
        tubeAdapter = null
        suggestionAdapter = null
        super.onDestroyView()
    }
}
