"""Exact IVF retrieval without keeping a second full index matrix in RAM."""
import gc
import logging

log=logging.getLogger("rvc.index")

class IndexedVectors:
    def __init__(self,index,np):
        self.index=index
        self.np=np
        self.d=int(index.d)

    def __getitem__(self,ids):
        coordinates=self.np.asarray(ids,dtype=self.np.int64)
        keys=self.np.ascontiguousarray(coordinates.reshape(-1))
        vectors=self.index.reconstruct_batch(keys)
        return self.np.asarray(vectors,dtype=self.np.float32).reshape((*coordinates.shape,self.d))

def compact_retrieval(rvc,faiss,np):
    # Upstream reconstructs *every* vector at engine creation, duplicating
    # the IVF Flat index. Reconstruct only the exact eight returned
    # neighbours when retrieving; validate values before dropping the copy.
    index=getattr(rvc,"index",None)
    dense=getattr(rvc,"big_npy",None)
    if index is None or not isinstance(dense,np.ndarray) or not len(dense):
        return False
    try:
        ivf=index if hasattr(index,"make_direct_map") else faiss.extract_index_ivf(index)
        ivf.make_direct_map()
        compact=IndexedVectors(index,np)
        keys=np.linspace(0,len(dense)-1,min(32,len(dense)),dtype=np.int64)
        if not np.array_equal(compact[keys],dense[keys]):
            log.warning("RVC_INDEX_COMPACTION_REJECTED vector mismatch")
            return False
        saved=dense.nbytes
        rvc.big_npy=compact
        del dense
        log.warning("RVC_INDEX_COMPACTED reclaimed_dense_bytes=%d",saved)
        return True
    except Exception:
        log.exception("RVC_INDEX_COMPACTION_UNAVAILABLE")
        return False

def release_idle_allocations():
    # Free temporary CPU allocator arenas after archive/model/shape warmup.
    # Never discard an engine or change the pinned index data.
    gc.collect()
    try:
        import ctypes
        trim=ctypes.CDLL(None).malloc_trim
        trim.argtypes=[ctypes.c_size_t]
        trim.restype=ctypes.c_int
        trim(0)
    except (OSError,AttributeError):
        pass
