"""Real Tk regressions for menu selection, dismissal and ownership."""
import tkinter as tk
import unittest

from ui_theme import BG, Button, MenuItem, PopupMenu


class PopupMenuTests(unittest.TestCase):
    def setUp(self):
        self.root = tk.Tk()
        self.root.configure(bg=BG)
        self.root.geometry("420x300+40+40")
        self.errors = []
        self.root.report_callback_exception = lambda *error: self.errors.append(error)
        self.anchor = Button(self.root, text="打开菜单")
        self.anchor.pack(padx=20, pady=20)
        self.root.update()
        self.calls = []
        self.addCleanup(self.cleanup)

    def cleanup(self):
        popup = getattr(self.root, "_theme_popup", None)
        if popup is not None:
            popup.close(restore_focus=False)
        for token in self.root.tk.call("after", "info"):
            self.root.after_cancel(token)
        self.root.destroy()
        self.assertEqual(self.errors, [])

    def menu(self, items=None):
        popup = PopupMenu(self.root, items or [
            MenuItem("第一项", lambda: self.calls.append(1), checked=True),
            None,
            MenuItem("不可用", lambda: self.calls.append(2), enabled=False),
            MenuItem("最后一项", lambda: self.calls.append(3)),
        ]).show(self.anchor)
        self.root.update()
        self.assertTrue(popup.winfo_exists())
        return popup

    def test_keyboard_skips_disabled_items_and_releases_grab_before_command(self):
        def selected():
            self.assertIsNone(self.root.grab_current())
            self.calls.append(3)
        popup = self.menu([
            MenuItem("第一项", lambda: None, checked=True), None,
            MenuItem("不可用", lambda: self.fail("disabled item invoked"), enabled=False),
            MenuItem("最后一项", selected),
        ])
        popup.canvas.event_generate("<Down>")
        popup.canvas.event_generate("<Return>")
        self.root.update()
        self.assertEqual(self.calls, [3])
        self.assertIsNone(self.root._theme_popup)
        self.assertIs(self.root.focus_get(), self.anchor)

    def test_escape_cancels_without_invoking(self):
        popup = self.menu()
        popup.canvas.event_generate("<Escape>")
        self.root.update()
        self.assertEqual(self.calls, [])
        self.assertIsNone(self.root.grab_current())
        self.assertFalse(popup.winfo_exists())

    def test_mouse_click_invokes_only_the_released_row(self):
        popup = self.menu()
        _, top, bottom = popup._rows[3]
        y = (top + bottom) // 2
        popup.canvas.event_generate("<Motion>", x=55, y=y)
        popup.canvas.event_generate("<ButtonPress-1>", x=55, y=y)
        popup.canvas.event_generate("<ButtonRelease-1>", x=55, y=y)
        self.root.update()
        self.assertEqual(self.calls, [3])
        self.assertIsNone(self.root.grab_current())

    def test_click_outside_closes_without_selecting(self):
        popup = self.menu()
        popup.canvas.event_generate("<ButtonPress-1>", x=-20, y=-20)
        self.root.update()
        self.assertFalse(popup.winfo_exists())
        self.assertEqual(self.calls, [])
        self.assertIsNone(self.root.grab_current())

    def test_reopening_replaces_previous_menu_and_preserves_other_bindings(self):
        events = []
        self.root.bind("<Configure>", lambda event: events.append(event.widget), add="+")
        first = self.menu()
        second = self.menu()
        self.assertFalse(first.winfo_exists())
        self.assertIs(self.root.grab_current(), second)
        second.close()
        self.root.event_generate("<Configure>")
        self.root.update()
        self.assertIn(self.root, events)

    def test_anchor_destroy_and_owner_minimize_dismiss(self):
        popup = self.menu()
        self.anchor.destroy()
        self.root.update()
        self.assertFalse(popup.winfo_exists())
        self.anchor = Button(self.root, text="另一个入口")
        self.anchor.pack()
        self.root.update()
        popup = self.menu()
        self.root.iconify()
        self.root.update()
        self.assertFalse(popup.winfo_exists())
        self.assertIsNone(self.root.grab_current())
        self.root.deiconify()

    def test_topmost_owner_stack_changes_keep_menu_open_but_movement_dismisses(self):
        self.root.attributes("-topmost", True)
        self.root.update()
        popup = self.menu()
        self.root.event_generate("<Configure>")
        self.root.update()
        self.assertTrue(popup.winfo_exists())
        self.root.geometry("420x300+60+60")
        self.root.update()
        self.assertFalse(popup.winfo_exists())
        self.assertIsNone(self.root.grab_current())

    def test_popup_clamps_to_work_area_and_flips_above_bottom_anchor(self):
        popup = PopupMenu(self.root, [MenuItem("动作", lambda: None)])
        popup._work_area = lambda x, y: (0, 0, 420, 300)
        popup.show(x=1000, y=1000)
        self.root.update()
        self.assertLessEqual(popup.winfo_x() + popup.winfo_width(), 412)
        self.assertLessEqual(popup.winfo_y() + popup.winfo_height(), 292)
        popup.close()
        self.anchor.pack_forget()
        self.anchor.place(x=240, y=230)
        self.root.update()
        popup = PopupMenu(self.root, [MenuItem("动作", lambda: None)])
        popup._work_area = lambda x, y: (0, 0, 420, 300)
        popup.show(self.anchor)
        self.root.update()
        self.assertLess(popup.winfo_y() + popup.winfo_height(), self.anchor.winfo_rooty())


if __name__ == "__main__":
    unittest.main(verbosity=2)
