import unittest
from types import SimpleNamespace
import numpy as np
from index_vectors import compact_retrieval,IndexedVectors
class IndexVectorsTest(unittest.TestCase):
    def test_exact_batched_neighbors_replace_dense_copy(self):
        class Index:
            d=3
            def __init__(self):self.vectors=np.arange(30,dtype=np.float32).reshape(10,3);self.mapped=False
            def make_direct_map(self):self.mapped=True
            def reconstruct_batch(self,keys):
                assert self.mapped
                return self.vectors[keys].copy()
        index=Index(); dense=index.vectors.copy()
        rvc=SimpleNamespace(index=index,big_npy=dense)
        self.assertTrue(compact_retrieval(rvc,None,np))
        self.assertIsInstance(rvc.big_npy,IndexedVectors)
        ids=np.array([[9,0,9,5],[1,4,2,4]])
        np.testing.assert_array_equal(rvc.big_npy[ids],dense[ids])
    def test_mismatch_retains_original_matrix(self):
        index=SimpleNamespace(d=2,make_direct_map=lambda:None,reconstruct_batch=lambda ids:np.zeros((len(ids),2),dtype=np.float32))
        dense=np.ones((5,2),dtype=np.float32);rvc=SimpleNamespace(index=index,big_npy=dense)
        self.assertFalse(compact_retrieval(rvc,None,np))
        self.assertIs(rvc.big_npy,dense)
