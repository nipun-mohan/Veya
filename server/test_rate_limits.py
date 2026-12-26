import unittest
from unittest.mock import patch

from fastapi import HTTPException

from server.app import SlidingWindowRateLimiter, enforce_processing_rate_limit


class ProcessingRateLimitTests(unittest.IsolatedAsyncioTestCase):
    async def test_tones_allow_exploration_and_return_retry_time(self):
        with patch('server.app.rate_limiter', SlidingWindowRateLimiter()):
            for _ in range(180):
                await enforce_processing_rate_limit('user', 'styles')
            with self.assertRaises(HTTPException) as caught:
                await enforce_processing_rate_limit('user', 'styles')
            self.assertEqual(caught.exception.status_code, 429)
            self.assertGreaterEqual(int(caught.exception.headers['Retry-After']), 1)
            await enforce_processing_rate_limit('another-user', 'styles')
            await enforce_processing_rate_limit('user', 'translate')

    async def test_other_processing_has_its_own_limit(self):
        with patch('server.app.rate_limiter', SlidingWindowRateLimiter()):
            for _ in range(120):
                await enforce_processing_rate_limit('user', 'translate')
            with self.assertRaises(HTTPException) as caught:
                await enforce_processing_rate_limit('user', 'translate')
            self.assertEqual(caught.exception.status_code, 429)
