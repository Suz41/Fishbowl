import importlib.util
import os
import pathlib
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "prune_system_shadow_links",
    pathlib.Path(__file__).with_name("prune-system-shadow-links.py"),
)
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


class PruneSystemShadowLinksTest(unittest.TestCase):
    def test_parse_dt_needed_extracts_exact_names(self):
        dyn = (
            " 0x0000000000000001 (NEEDED)       Shared library: [libssl.so.3]\n"
            " 0x0000000000000001 (NEEDED)       Shared library: [libOpenCL.so]\n"
            " 0x000000000000000e (SONAME)       Library soname: [libavformat.so]\n"
        )
        self.assertEqual(m.parse_dt_needed(dyn), {"libssl.so.3", "libOpenCL.so"})

    def test_removes_unused_shadow_symlinks_and_keeps_versioned_and_opencl(self):
        with tempfile.TemporaryDirectory() as tmp:
            lib = pathlib.Path(tmp)
            versioned_ssl = lib / "libssl.so.3"
            versioned_ssl.write_bytes(b"ssl")
            opencl = lib / "libOpenCL.so"
            opencl.write_bytes(b"ocl")
            egl_v = lib / "libEGL.so.1"
            egl_v.write_bytes(b"egl")
            try:
                os.symlink("libEGL.so.1", lib / "libEGL.so")
                os.symlink("libssl.so.3", lib / "libssl.so")
            except OSError:
                self.skipTest("OS disallows unprivileged symlink creation")

            removed = m.prune_shadow_symlinks(lib, {"libssl.so.3", "libOpenCL.so"})
            self.assertEqual(len(removed), 2)
            self.assertFalse((lib / "libEGL.so").exists())
            self.assertFalse((lib / "libssl.so").exists())
            self.assertTrue(versioned_ssl.exists())
            self.assertTrue(egl_v.exists())
            self.assertTrue(opencl.exists())

    def test_refuses_to_remove_symlink_referenced_by_dt_needed(self):
        with tempfile.TemporaryDirectory() as tmp:
            lib = pathlib.Path(tmp)
            (lib / "libexpat.so.1").write_bytes(b"expat")
            try:
                os.symlink("libexpat.so.1", lib / "libexpat.so")
            except OSError:
                self.skipTest("OS disallows unprivileged symlink creation")

            with self.assertRaisesRegex(ValueError, "libexpat.so"):
                m.prune_shadow_symlinks(lib, {"libexpat.so"})
            self.assertTrue((lib / "libexpat.so").is_symlink())


if __name__ == "__main__":
    unittest.main()
