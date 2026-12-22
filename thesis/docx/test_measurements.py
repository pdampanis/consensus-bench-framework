#!/usr/bin/env python3
"""The Word build reads each measured value whole: python3 docx/test_measurements.py"""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import config
import tex2pandoc


class Measurements(unittest.TestCase):
    def read(self, text):
        root, config.ROOT = config.ROOT, tempfile.mkdtemp()
        try:
            os.mkdir(os.path.join(config.ROOT, 'data'))
            with open(os.path.join(config.ROOT, 'data', 'measurements.tex'),
                      'w', encoding='utf-8') as f:
                f.write(text)
            return tex2pandoc.measurements()
        finally:
            config.ROOT = root

    def test_value_with_braces_is_not_cut(self):
        self.assertEqual(
            self.read('\\declaremeasurement{d}{\\ensuremath{-}1.00}\n'),
            {'d': '\\ensuremath{-}1.00'})

    def test_value_with_a_percent_sign_is_not_cut(self):
        self.assertEqual(
            self.read('\\declaremeasurement{p}{40\\%} % a comment\n'),
            {'p': '40\\%'})


if __name__ == '__main__':
    unittest.main()
