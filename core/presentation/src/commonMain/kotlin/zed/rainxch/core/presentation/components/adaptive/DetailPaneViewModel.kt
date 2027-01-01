package zed.rainxch.core.presentation.components.adaptive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

// Lives in the navigation entry. The detail pane leaves the composition on a rotation and while
// another page covers it, and its page has to survive both.
internal class DetailPaneViewModel : ViewModel() {
    private val owners = mutableMapOf<String, ViewModelStoreOwner>()

    fun ownerOf(contentKey: String): ViewModelStoreOwner = owners.getOrPut(contentKey) { DetailPaneOwner() }

    fun keepOnly(contentKey: String?) {
        val closed = owners.filterKeys { it != contentKey }
        owners.keys.removeAll(closed.keys)
        closed.values.forEach { it.viewModelStore.clear() }
    }

    override fun onCleared() {
        keepOnly(null)
    }
}

private class DetailPaneOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}
