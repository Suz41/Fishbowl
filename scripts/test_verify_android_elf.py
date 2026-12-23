import importlib.util
import pathlib
import unittest

spec = importlib.util.spec_from_file_location("verify_android_elf", pathlib.Path(__file__).with_name("verify-android-elf.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

HEADER = "Class: ELF64\nType: DYN (Position-Independent Executable file)\nMachine: AArch64"
LOAD = "LOAD 0x004000 0x00004000 0x00004000 0x100 0x100 R E 0x4000"
INTERP = "[Requesting program interpreter: /system/bin/linker64]"


class ElfValidation(unittest.TestCase):
    def test_valid_executable(self):
        m.validate(HEADER, LOAD + "\n" + INTERP, True)

    def test_valid_shared_object(self):
        m.validate(HEADER, LOAD, False)

    def test_reject_wrong_cpu(self):
        with self.assertRaisesRegex(ValueError, 'AArch64'):
            m.validate(HEADER.replace("AArch64", "X86-64"), LOAD, False)

    def test_reject_non_pie(self):
        with self.assertRaisesRegex(ValueError, 'DYN'):
            m.validate(HEADER.replace("DYN", "EXEC"), LOAD, True)

    def test_reject_linux_interpreter(self):
        with self.assertRaisesRegex(ValueError, 'linker64'):
            m.validate(HEADER, LOAD + "\n[Requesting program interpreter: /lib/ld-linux-aarch64.so.1]", True)

    def test_reject_4k_alignment(self):
        with self.assertRaisesRegex(ValueError, '16 KiB'):
            m.validate(HEADER, LOAD.rsplit(" ", 1)[0] + " 0x1000", False)

    def test_reject_noncongruent_segment(self):
        with self.assertRaisesRegex(ValueError, '16 KiB'):
            m.validate(HEADER, LOAD.replace("0x004000", "0x004100", 1), False)

    def test_reject_missing_load(self):
        with self.assertRaisesRegex(ValueError, 'PT_LOAD'):
            m.validate(HEADER, "", False)


if __name__ == "__main__":
    unittest.main()
