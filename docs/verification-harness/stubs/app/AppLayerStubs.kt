package androidx.datastore.core

import kotlinx.coroutines.flow.Flow

/* HARNESS-ONLY compile stubs mirroring the real androidx signatures used by the (unchanged) data/app layer. */
interface DataStore<T> { val data: Flow<T> }
