"""Executable examples for the production source boundary."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_architecture as check


class ArchitectureTest(unittest.TestCase):
    def test_no_production_layer_imports_the_ui(self):
        self.assertEqual([], check.all_dependencies())

    def test_detects_import_qualified_name_and_alias(self):
        for usage in ("import com.myAllVideoBrowser.ui.main.home.MainActivity as Destination",
                      "val value: com.myAllVideoBrowser.ui.player.Position",
                      "val type = com.myAllVideoBrowser.\n    ui.home.Tab::class"):
            with self.subTest(usage=usage):
                self.assertTrue(check.dependency_issues("java/com/myAllVideoBrowser/data/A.kt", usage))

    def test_exceptions_are_limited_to_the_existing_assembly_boundaries(self):
        for path in ("di/module/UtilModule.kt", "util/fragment/FragmentFactory.kt", "ui/main/App.kt"):
            self.assertTrue(check.composition_or_ui("java/com/myAllVideoBrowser/" + path))
        for path in ("diagonal/A.kt", "util/ui/A.kt", "util/fragment/Other.kt", "data/FragmentFactory.kt"):
            self.assertFalse(check.composition_or_ui("kotlin/com/myAllVideoBrowser/" + path))

    def test_packaged_types_include_no_retired_generated_factories(self):
        retired = "ui/main/home/browser/BrowserAdFilterRuleProvider_Factory"
        self.assertEqual({retired}, check.retired_descriptors(
            f"Lcom/myAllVideoBrowser/{retired};".encode("utf-8")
        ))
        self.assertFalse(check.retired_descriptors(
            b"Lcom/myAllVideoBrowser/contentblock/BrowserAdFilterRuleProvider_Factory;"
        ))

    def test_added_reactive_and_binding_code_is_rejected(self):
        for text in ("import io.reactivex.rxjava3.core.Single", "val f = ObservableField(true)",
                     "val next = Single.just(item)", "val list: Observable<Items>"):
            self.assertTrue(check.stack_issue("Example.kt", text))
        for text in ('android:text="@{state.label}"', 'android:checked="@={state.value}"'):
            self.assertTrue(check.stack_issue("layout.xml", text))
        self.assertIsNone(check.stack_issue("Model.kt", "val items: StateFlow<List<Item>>"))
        self.assertIsNone(check.stack_issue("view.xml", 'android:text="@string/title"'))


if __name__ == "__main__":
    unittest.main()
