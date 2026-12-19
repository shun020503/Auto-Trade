package com.example.mybot.feature.trade.presentation

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.DialogSymbolPickerBinding
import com.example.mybot.databinding.ItemSymbolPickBinding
import kotlinx.coroutines.launch
import java.util.Locale

class SymbolPickerDialog : DialogFragment() {

    private var _binding: DialogSymbolPickerBinding? = null
    private val binding get() = _binding!!

    private var allPairs: List<MarketPairTicker> = emptyList()
    private var currentQuery: String = ""
    private var adapter: PickAdapter? = null

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogSymbolPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val container = requireContext().appContainer
        val exceptionHandler = createSafeExceptionHandler(container.logger, "TRADE", "PICKER")
        allPairs = container.marketRepository.tickers.value

        val pickAdapter = PickAdapter { selected ->
            viewLifecycleOwner.lifecycleScope.launch(exceptionHandler) {
                container.selectTradingSettingsUseCase(symbol = selected.symbol)
            }
            dismiss()
        }
        adapter = pickAdapter
        binding.rvPickerSymbols.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPickerSymbols.adapter = pickAdapter
        binding.rvPickerSymbols.itemAnimator = null
        binding.btnClosePicker.setOnClickListener { dismiss() }

        submitFiltered()

        binding.etPickerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                currentQuery = s?.toString()?.trim()?.uppercase(Locale.US).orEmpty()
                submitFiltered()
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.marketRepository.tickers.collect { tickers ->
                    allPairs = tickers
                    submitFiltered()
                }
            }
        }
    }

    private fun submitFiltered() {
        val filtered = if (currentQuery.isEmpty()) {
            allPairs
        } else {
            allPairs.filter {
                it.symbol.uppercase(Locale.US).contains(currentQuery) ||
                    it.capTierLabel.uppercase(Locale.US).contains(currentQuery)
            }
        }
        adapter?.submitList(filtered)
    }

    override fun onDestroyView() {
        binding.rvPickerSymbols.adapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }

    private class PickAdapter(
        private val onClick: (MarketPairTicker) -> Unit
    ) : ListAdapter<MarketPairTicker, PickAdapter.VH>(DIFF) {

        class VH(val binding: ItemSymbolPickBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val holder = VH(ItemSymbolPickBinding.inflate(LayoutInflater.from(parent.context), parent, false))
            holder.binding.root.setOnClickListener {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION) onClick(getItem(idx))
            }
            return holder
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            val b = holder.binding
            b.tvPickSymbol.text = item.symbol
            b.tvPickTier.text = if (item.volumeUsdt.isFinite() && item.volumeUsdt > 0.0) {
                "${item.capTierLabel} • KL \$${PriceFormatter.formatCompactUsd(item.volumeUsdt)}"
            } else {
                item.capTierLabel
            }
            b.tvPickPrice.text = PriceFormatter.formatSmartPrice(item.price)
            b.tvPickChange.text = UiExtensions.formatSignedPct(item.change24h)
            b.tvPickChange.setTextColor(UiExtensions.pnlColor(b.root.context, item.change24h))
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<MarketPairTicker>() {
                override fun areItemsTheSame(oldItem: MarketPairTicker, newItem: MarketPairTicker): Boolean =
                    oldItem.symbol == newItem.symbol

                override fun areContentsTheSame(oldItem: MarketPairTicker, newItem: MarketPairTicker): Boolean =
                    oldItem == newItem
            }
        }
    }

    companion object {
        const val TAG = "SymbolPickerDialog"
    }
}
