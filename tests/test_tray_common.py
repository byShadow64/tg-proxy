import unittest
from unittest import mock

from utils import tray_common


class CheckUpdateAsyncTest(unittest.TestCase):
    def test_disabled_check_does_not_start_a_thread(self):
        called = []
        with mock.patch.object(tray_common.threading, 'Thread') as thread:
            tray_common.check_update_async(
                {'check_updates': False}, lambda: False, lambda v, u: called.append(v),
            )
        thread.assert_not_called()
        self.assertEqual(called, [])

    def test_update_is_reported_to_the_handler(self):
        status = {'has_update': True, 'latest': '2.0.0', 'html_url': 'https://x.invalid/r'}
        seen = []
        with mock.patch.object(tray_common.threading, 'Thread') as thread, \
                mock.patch.object(tray_common.threading, 'Timer'), \
                mock.patch.object(tray_common.time, 'sleep'), \
                mock.patch('utils.update_check.run_check'), \
                mock.patch('utils.update_check.get_status', return_value=status):
            tray_common.check_update_async(
                {'check_updates': True}, lambda: False,
                lambda version, url: seen.append((version, url)),
            )
            thread.call_args.kwargs['target']()

        self.assertEqual(seen, [('2.0.0', 'https://x.invalid/r')])

    def test_no_update_means_no_handler_call(self):
        seen = []
        with mock.patch.object(tray_common.threading, 'Thread') as thread, \
                mock.patch.object(tray_common.threading, 'Timer'), \
                mock.patch.object(tray_common.time, 'sleep'), \
                mock.patch('utils.update_check.run_check'), \
                mock.patch('utils.update_check.get_status',
                           return_value={'has_update': False}):
            tray_common.check_update_async(
                {'check_updates': True}, lambda: False,
                lambda version, url: seen.append(version),
            )
            thread.call_args.kwargs['target']()

        self.assertEqual(seen, [])

    def test_periodic_check_stops_after_preference_is_disabled(self):
        cfg = {'check_updates': True}
        with mock.patch.object(tray_common.threading, 'Thread') as thread, \
                mock.patch.object(tray_common.threading, 'Timer') as timer, \
                mock.patch.object(tray_common.time, 'sleep'), \
                mock.patch('utils.update_check.run_check') as check, \
                mock.patch('utils.update_check.get_status', return_value={'has_update': False}):
            tray_common.check_update_async(cfg, lambda: False, lambda *_: None)
            thread.call_args.kwargs['target']()
            self.assertEqual(check.call_count, 1)
            callback = timer.call_args.args[1]
            callback()
            self.assertEqual(check.call_count, 2)
            cfg['check_updates'] = False
            callback()
            self.assertEqual(check.call_count, 2)

    def test_startup_only_checks_once_and_never_arms_a_timer(self):
        status = {'has_update': True, 'latest': '2.0.0', 'html_url': 'https://x.invalid/r'}
        handler = mock.Mock()
        with mock.patch.object(tray_common.threading, 'Thread') as thread, \
                mock.patch.object(tray_common.threading, 'Timer') as timer, \
                mock.patch.object(tray_common.time, 'sleep'), \
                mock.patch('utils.update_check.run_check') as check, \
                mock.patch('utils.update_check.get_status', return_value=status):
            tray_common.check_update_async({}, lambda: False, handler, interval=None)
            thread.call_args.kwargs['target']()

        check.assert_called_once_with(tray_common.__version__)
        handler.assert_called_once_with('2.0.0', 'https://x.invalid/r')
        timer.assert_not_called()

    def test_disabling_checks_during_startup_does_not_handle_the_offer(self):
        cfg = {'check_updates': True}
        handler = mock.Mock()
        with mock.patch.object(tray_common.threading, 'Thread') as thread, \
                mock.patch.object(tray_common.threading, 'Timer') as timer, \
                mock.patch.object(tray_common.time, 'sleep'), \
                mock.patch('utils.update_check.run_check', side_effect=lambda _: cfg.update(check_updates=False)), \
                mock.patch('utils.update_check.get_status', return_value={'has_update': True}):
            tray_common.check_update_async(cfg, lambda: False, handler, interval=None)
            thread.call_args.kwargs['target']()

        handler.assert_not_called()
        timer.assert_not_called()


if __name__ == '__main__':
    unittest.main()
