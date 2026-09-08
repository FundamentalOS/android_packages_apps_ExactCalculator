/*
 * SPDX-FileCopyrightText: 2016 The Android Open Source Project
 * SPDX-FileCopyrightText: The FundamentalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.calculator2

import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

import androidx.recyclerview.widget.RecyclerView

import java.util.Calendar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import kotlin.math.min

/**
 * Adapter for RecyclerView of HistoryItems.
 *
 * The rows are the expressions with a positive index, newest first: row `position` shows the
 * expression at index `maxIndex - position`. Their items, which take a database read each, are
 * loaded on [scope] off the UI thread ahead of the rows being bound (see prefetch()), and on
 * the UI thread only for a row bound before that has caught up. An expression never changes
 * once stored, so items are kept across refreshes: a panel opened again does not read the rows
 * it showed before again.
 */
class HistoryAdapter(private val scope: CoroutineScope) : RecyclerView.Adapter<HistoryAdapter.ViewHolder>() {

    lateinit var evaluator: Evaluator

    /** The items by position, null where not loaded yet; one empty item when the history is empty. */
    private var dataSet: MutableList<HistoryItem?> = mutableListOf(HistoryItem())

    /** The index of the newest expression, shown at position 0; 0 when the history is empty. */
    private var maxIndex = 0L

    /** The positions being loaded off the UI thread. */
    private val loading = HashSet<Int>()

    private val calendar: Calendar = Calendar.getInstance()

    init {
        setHasStableIds(true)
    }

    /**
     * Show the expressions up to [maxIndex], newest first. The items already loaded for those
     * shown before are kept, and the first rows not loaded yet are read in the background at
     * once.
     */
    fun setHistory(maxIndex: Long) {
        val count = maxIndex.toInt()
        val kept = dataSet.filterNotNull().filterNot { it.isEmptyView }
        this.maxIndex = maxIndex
        dataSet = if (count == 0) mutableListOf(HistoryItem()) else MutableList(count) { null }
        for (item in kept) {
            val position = (maxIndex - item.evaluatorIndex).toInt()
            if (position in 0 until count) dataSet[position] = item
        }
        loading.clear()
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
        prefetch(-1)
    }

    /** The history has been erased: show the placeholder, without reading anything. */
    fun clear() = setHistory(0)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == HISTORY_VIEW_TYPE) {
            HistoryViewHolder(inflater.inflate(R.layout.history_item, parent, false))
        } else {
            EmptyViewHolder(inflater.inflate(R.layout.empty_history_view, parent, false))
        }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        // The rows the user is scrolling towards are read while this one is on screen.
        prefetch(position)
        if (item.isEmptyView || holder !is HistoryViewHolder) return

        holder.formula.text = item.formula
        // Note: HistoryItems that are not the current expression will always have interesting ops.
        holder.result.setEvaluator(evaluator, item.evaluatorIndex)
        if (item.evaluatorIndex == Evaluator.HISTORY_MAIN_INDEX) return
        // If the previous item occurred on the same date, the current item does not need
        // a date header.
        if (shouldShowHeader(position, item)) {
            holder.date.text = item.dateString
            // Special case -- very first item should not have a divider above it.
            holder.divider.isVisible = position != itemCount - 1
        } else {
            holder.date.isVisible = false
            holder.divider.isInvisible = true
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        if (holder !is HistoryViewHolder) return
        evaluator.cancel(holder.itemId, true)

        holder.date.isVisible = true
        holder.divider.isVisible = true
        holder.date.text = null
        holder.formula.text = null
        holder.result.text = null

        super.onViewRecycled(holder)
    }

    // The ids are known without loading the items; the empty item has id 0.
    override fun getItemId(position: Int) = maxIndex - position

    override fun getItemViewType(position: Int) = if (maxIndex == 0L) EMPTY_VIEW_TYPE else HISTORY_VIEW_TYPE

    override fun getItemCount() = dataSet.size

    private fun shouldShowHeader(position: Int, item: HistoryItem): Boolean {
        // First/oldest element should always show the header.
        if (position == itemCount - 1) return true
        // We need to use Calendars to determine this because of Daylight Savings.
        return dayOf(item.timeInMillis) != dayOf(getItem(position + 1).timeInMillis)
    }

    /** Year and day of year of the given time, in the local time zone. */
    private fun dayOf(timeInMillis: Long): Pair<Int, Int> {
        calendar.timeInMillis = timeInMillis
        return calendar.get(Calendar.YEAR) to calendar.get(Calendar.DAY_OF_YEAR)
    }

    /** The item at [position], read on the UI thread if it has not been loaded yet. */
    private fun getItem(position: Int): HistoryItem =
        dataSet[position] ?: loadItem(maxIndex - position).also { dataSet[position] = it }

    /** Reads the expression from the database unless it is cached; callable from any thread. */
    private fun loadItem(evaluatorIndex: Long) = HistoryItem(
        evaluatorIndex,
        evaluator.getTimeStamp(evaluatorIndex),
        evaluator.getExprAsSpannable(evaluatorIndex)
    )

    /**
     * Load the up to PREFETCH_ROWS items after [position] that are neither loaded nor being
     * loaded, off the UI thread. A row bound before its item arrives is loaded on the UI thread
     * as before, and the item that arrives later is dropped, as is everything loaded for a
     * list that has been replaced meanwhile.
     */
    private fun prefetch(position: Int) {
        val list = dataSet
        val positions = (position + 1..min(position + PREFETCH_ROWS, list.size - 1))
            .filter { list[it] == null && it !in loading }
        if (positions.isEmpty()) return
        loading += positions
        val maxIndex = maxIndex
        scope.launch {
            val items = try {
                withContext(Dispatchers.IO) { positions.map { loadItem(maxIndex - it) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // The history may have been erased under the read; its rows go with it.
                Log.w(TAG, "Loading history rows failed", e)
                null
            }
            if (dataSet !== list) return@launch
            loading -= positions
            if (items == null) return@launch
            positions.forEachIndexed { i, p -> if (list[p] == null) list[p] = items[i] }
        }
    }

    sealed class ViewHolder(v: View) : RecyclerView.ViewHolder(v)

    class EmptyViewHolder(v: View) : ViewHolder(v)

    class HistoryViewHolder(v: View) : ViewHolder(v) {
        val date: TextView = v.findViewById(R.id.history_date)
        val formula: AlignedTextView = v.findViewById(R.id.history_formula)
        val result: CalculatorResult = v.findViewById(R.id.history_result)
        val divider: View = v.findViewById(R.id.history_divider)
    }

    companion object {
        private const val TAG = "HistoryAdapter"

        private const val EMPTY_VIEW_TYPE = 0
        const val HISTORY_VIEW_TYPE = 1

        /** Rows read ahead of the one being bound: a couple of screens' worth. */
        private const val PREFETCH_ROWS = 24
    }
}
