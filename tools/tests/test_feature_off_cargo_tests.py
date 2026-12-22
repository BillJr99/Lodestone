"""Keep feature-off crate tests out of the workspace's sim feature unification."""
import os
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def assert_standalone_tests(test, text):
    test.assertRegex(text, r"cargo test -p ferrite-app(?:\s|$)")
    test.assertRegex(text, r"cargo test -p ferrite-core(?:\s|$)")
    # The feature-off run (no line commands, no satellite prediction) stays green.
    test.assertRegex(text, r"cargo test -p ferrite-app --no-default-features(?:\s|$)")


class FeatureOffCargoTests(unittest.TestCase):
    def test_ci_runs_app_and_core_as_standalone_packages(self):
        with open(os.path.join(ROOT, ".github/workflows/ci.yml")) as f:
            assert_standalone_tests(self, f.read())

    def test_just_test_runs_app_and_core_without_sim(self):
        with open(os.path.join(ROOT, "justfile")) as f:
            assert_standalone_tests(self, f.read())


if __name__ == "__main__":
    unittest.main()
