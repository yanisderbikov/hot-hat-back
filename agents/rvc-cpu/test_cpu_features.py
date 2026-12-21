import unittest
from cpu_features import qualifies
class CpuEmbeddingTests(unittest.TestCase):
    def test_optimization_needs_speed_and_accuracy_on_every_probe(self):
        good=(.995,.998,1.0,100,70)
        self.assertTrue(qualifies([good,good]))
        self.assertFalse(qualifies([good,(.97,.999,1.0,100,40)]))
        self.assertFalse(qualifies([good,(.99,.996,1.0,100,85)]))
        self.assertFalse(qualifies([good,(.99,.996,.90,100,30)]))
        self.assertFalse(qualifies([]))
