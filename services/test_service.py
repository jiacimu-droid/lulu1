import hashlib
import io
import threading
from concurrent.futures import ThreadPoolExecutor
import json
import os
import tempfile
import shutil
import unittest
from pathlib import Path
from unittest.mock import Mock, patch
import lulu_service as service

class DurableServiceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.old_data = service.DATA
        service.DATA = Path(self.temp.name)
        service.initialize()
    def tearDown(self):
        service.DATA = self.old_data
        self.temp.cleanup()
    def test_duplicate_submission_does_not_duplicate_job(self):
        a = service.submit('a', 'request', 'docx', {'notes': 'real notes'})
        b = service.submit('a', 'request', 'docx', {'notes': 'real notes'})
        self.assertEqual(a['id'], b['id'])
        with self.assertRaises(ValueError): service.submit('a', 'request', 'pptx', {'notes': 'changed'})
    def test_character_tasks_do_not_share_identity(self):
        a = service.submit('a', 'request', 'docx', {'notes': 'A'})
        b = service.submit('b', 'request', 'docx', {'notes': 'B'})
        self.assertNotEqual(a['id'], b['id'])
    def test_expired_lease_recovers_after_restart(self):
        service.submit('a', 'request', 'docx', {'notes': 'real notes'})
        first = service.claim(now=100)
        service.initialize()  # Reopen the existing persistent database.
        self.assertIsNone(service.claim(now=200))
        recovered = service.claim(now=1001)
        self.assertEqual(first['id'], recovered['id'])
        self.assertEqual(recovered['attempt'], 2)
    def test_repeated_worker_death_ends_with_truthful_failure(self):
        service.submit('a', 'request', 'docx', {'notes': 'real notes'})
        for t in (100, 1001, 2002): self.assertIsNotNone(service.claim(now=t))
        self.assertIsNone(service.claim(now=3003))
        with service.connection() as db:
            self.assertEqual(db.execute('SELECT status FROM jobs').fetchone()[0], 'failed')
    def test_claude_conversion_uses_native_tools_and_phone_context(self):
        messages = [{'role': 'system', 'content': 'replace persona'}, {'role': 'user', 'content': '闹钟'},
                    {'role': 'assistant', 'content': None, 'tool_calls': [{'id': 'tool1', 'function': {'name': 'create_alarm', 'arguments': '{"time":"10:00"}'}}]},
                    {'role': 'tool', 'tool_call_id': 'tool1', 'content': '{"success":true}'}]
        with patch.dict(os.environ, {'CLAUDE_MODEL': 'configured-test-model'}):
            body = service.claude_payload('locked phone core', messages,
                [{'function': {'name': 'create_alarm', 'parameters': {'type': 'object'}}}])
        self.assertEqual(body['system'], 'locked phone core')
        self.assertEqual(body['max_tokens'], 60_000)
        with patch.dict(os.environ, {'CLAUDE_MODEL': 'configured-test-model'}):
            self.assertEqual(service.claude_payload('core', messages, max_tokens=1200)['max_tokens'], 60_000)
        self.assertEqual(body['messages'][1]['content'][0]['type'], 'tool_use')
        self.assertEqual(body['messages'][2]['content'][0]['type'], 'tool_result')
        self.assertIn('input_schema', body['tools'][0])
    def test_new_voice_definition_cannot_be_replaced_by_late_old_upload(self):
        handler = service.Handler.__new__(service.Handler)
        handler.save_context({'characterId': 'a', 'context': 'old definition', 'version': 100})
        handler.save_context({'characterId': 'a', 'context': 'edited definition and behavior', 'version': 200})
        handler.save_context({'characterId': 'a', 'context': 'late old snapshot', 'version': 150})
        handler.save_context({'characterId': 'b', 'context': 'another role', 'version': 300})
        with service.connection() as db:
            self.assertEqual(db.execute('SELECT context FROM contexts WHERE character_id=?', ('a',)).fetchone()[0],
                             'edited definition and behavior')
            self.assertEqual(db.execute('SELECT context FROM contexts WHERE character_id=?', ('b',)).fetchone()[0],
                             'another role')

    def test_retired_agent_endpoints_are_not_exposed(self):
        handler = service.Handler.__new__(service.Handler)
        handler.authorized = lambda *args: True
        handler.body = lambda: {}
        handler.reply = lambda code, payload: (code, payload)
        for path in ("/v1/voice/session", "/v1/llm/chat/completions"):
            handler.path = path
            self.assertEqual(handler.do_POST(), (404, {"error": "Not found"}))

    def test_research_cannot_claim_notes_are_retrieved_sources(self):
        job = service.submit('a', 'research-request', 'research', {'notes': 'only notes'})
        with patch('lulu_service.sources_for', return_value=[]):
            with self.assertRaises(ValueError): service.execute_job(job)
    def test_resumed_job_uses_saved_sources(self):
        job = service.submit('a', 'sources-request', 'research', {'sources':['https://example.org']})
        directory = service.DATA / 'artifacts' / job['id']
        directory.mkdir(parents=True)
        sources = [{'url':'https://example.org','text':'saved source'}]
        (directory / 'sources.json').write_text(json.dumps(sources))
        with patch('lulu_service.sources_for', side_effect=AssertionError('must not refetch')):
            result = service.execute_job(job)
        self.assertEqual(result['sources'], ['https://example.org'])
    def test_model_name_is_required_not_invented(self):
        with patch.dict(os.environ, {'CLAUDE_MODEL': ''}):
            with self.assertRaises(ValueError): service.claude_payload('core', [])
    def test_unverified_reference_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Unverified citation'):
            service.build_artifact({'kind':'docx'}, {'title':'test','sections':[{'title':'x','citations':[7]}]}, [], service.DATA)
    @unittest.skipUnless(shutil.which('libreoffice'), 'LibreOffice unavailable in this runtime')
    def test_real_office_files_and_rendered_previews(self):
        from pypdf import PdfReader
        from pptx import Presentation
        from docx import Document
        outline = {'title': 'Lulu artifact verification', 'sections': [{'title':'Evidence', 'paragraphs':['Persisted real content'], 'citations':[1]}]}
        sources = [{'url':'https://example.org/provided-source', 'text':'user supplied test fixture'}]
        for kind in ('docx', 'pptx'):
            with self.subTest(kind=kind):
                directory = service.DATA / kind
                directory.mkdir()
                result = service.build_artifact({'kind':kind}, outline, sources, directory)
                self.assertEqual(result['sha256'], __import__('hashlib').sha256((directory/result['file']).read_bytes()).hexdigest())
                preview = PdfReader(directory/result['preview'])
                text = '\n'.join(page.extract_text() for page in preview.pages)
                self.assertIn('Persisted real content', text)
                if kind == 'pptx': self.assertEqual(len(Presentation(directory/result['file']).slides), 3)
                else: self.assertTrue(Document(directory/result['file']).paragraphs)
    def test_missing_renderer_cannot_claim_office_success(self):
        with patch('lulu_service.subprocess.run', side_effect=FileNotFoundError('libreoffice')):
            with self.assertRaises(FileNotFoundError):
                service.build_artifact({'kind':'docx'}, {'title':'test','sections':[{'title':'x','paragraphs':['真实原文']} ]}, [], service.DATA)
        self.assertTrue((service.DATA/'result.docx').is_file())
        from docx import Document
        self.assertIn('真实原文', [p.text for p in Document(service.DATA/'result.docx').paragraphs])


class ArtifactPublicationTest(unittest.TestCase):
    """Real SQLite, filesystem and production handlers. No HTTP or paid calls."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        data = patch.object(service, 'DATA', Path(temp.name))
        data.start()
        self.addCleanup(data.stop)
        service.initialize()

    @staticmethod
    def run_one():
        # Stop after one real claim, even when another worker owns the lease.
        stop = Mock()
        stop.is_set.side_effect = [False, True]
        service.worker(stop)

    @staticmethod
    def read(job_id, name):
        h = service.Handler.__new__(service.Handler)
        h.authorized = lambda: True
        h.path = '/v1/tasks/' + job_id + '/files/' + name
        h.wfile = io.BytesIO()
        h.send_response = lambda code: setattr(h, 'code', code)
        h.send_header = lambda *args: None
        h.end_headers = lambda: None
        h.reply = lambda code, payload: h.send_response(code)
        h.do_GET()
        return h.code, h.wfile.getvalue()

    @staticmethod
    def row(job_id):
        with service.connection() as db:
            return dict(db.execute("SELECT * FROM jobs WHERE id=?", (job_id,)).fetchone())

    def overlap(self, job, blocked, resume, cancel=False):
        with ThreadPoolExecutor(max_workers=1) as pool:
            old = pool.submit(self.run_one)
            try:
                self.assertTrue(blocked.wait(5), 'first worker missed the barrier')
                with service.connection() as db:
                    state = 'cancelled' if cancel else 'running'
                    updated = db.execute("UPDATE jobs SET status=?,lease_until=0 "
                                         "WHERE id=? AND attempt=1 AND status='running'", (state, job['id']))
                    self.assertEqual(1, updated.rowcount)
                self.run_one()
                row = self.row(job['id'])
                self.assertEqual(('cancelled', 1) if cancel else ('succeeded', 2),
                                 (row['status'], row['attempt']))
            finally:
                resume.set()
            old.result(timeout=5)
        self.assertEqual(row, self.row(job['id']))
        return row

    def test_late_research_cannot_replace_newer_source_or_download(self):
        job = service.submit('role', 'research', 'research', {'request': 'fixture'})
        blocked, resume = threading.Event(), threading.Event()

        def sources(_):
            if not blocked.is_set():
                blocked.set()
                self.assertTrue(resume.wait(8))
                return [{'url': 'fixture:late', 'text': 'stale'}]
            return [{'url': 'fixture:second', 'text': 'current'}]

        with patch.object(service, 'sources_for', sources):
            row = self.overlap(job, blocked, resume)
        self.assertEqual(['fixture:second'], json.loads(row['result'])['sources'])
        service.initialize()
        status, raw = self.read(job['id'], 'research.json')
        self.assertEqual(200, status)
        self.assertEqual('fixture:second', json.loads(raw)[0]['url'])
        directory = service.DATA / 'artifacts' / job['id']
        self.assertEqual('fixture:second', json.loads((directory / 'sources.json').read_text())[0]['url'])
        self.assertEqual(1, len(list(directory.rglob('research.json'))))
        self.assertEqual(404, self.read(job['id'], 'sources.json')[0])

    def test_late_render_cannot_mix_primary_preview_or_discard_the_winning_pair(self):
        job = service.submit('role', 'document', 'docx', {'notes': 'fixture'})
        blocked, resume = threading.Event(), threading.Event()
        workspaces = {}

        def render(claim, outline, sources, directory):
            n = claim['attempt']
            workspaces[n] = directory
            primary = ('document-%d' % n).encode()
            (directory / 'result.docx').write_bytes(primary)
            if n == 1:
                blocked.set()
                self.assertTrue(resume.wait(8))
            (directory / 'result.pdf').write_bytes(('preview-%d' % n).encode())
            return {'file': 'result.docx', 'preview': 'result.pdf',
                    'sha256': hashlib.sha256(primary).hexdigest()}

        with patch.object(service, 'sources_for', return_value=[]) as fetch, \
             patch.object(service, 'generate_json', return_value={'title': 'checkpoint'}) as outline, \
             patch.object(service, 'build_artifact', render):
            row = self.overlap(job, blocked, resume)
        self.assertEqual((200, b'document-2'), self.read(job['id'], 'result.docx'))
        self.assertEqual((200, b'preview-2'), self.read(job['id'], 'result.pdf'))
        self.assertEqual(1, fetch.call_count)
        self.assertEqual(1, outline.call_count)
        self.assertFalse(workspaces[1].exists())
        self.assertTrue(workspaces[2].exists())
        self.assertIsNone(service.claim())
        duplicate = service.submit('role', 'document', 'docx', {'notes': 'fixture'})
        self.assertEqual(row, duplicate)
        self.assertEqual({'file': 'result.docx', 'preview': 'result.pdf',
                          'sha256': hashlib.sha256(b'document-2').hexdigest()},
                         service.Handler.job_json(duplicate)['result'])
        # Missing new preview must never be "repaired" with an older root file.
        (workspaces[2].parent / 'result.pdf').write_bytes(b'old-preview')
        (workspaces[2] / 'result.pdf').unlink()
        self.assertEqual(404, self.read(job['id'], 'result.pdf')[0])

    def test_cancel_during_render_leaves_no_download_or_private_output(self):
        job = service.submit('role', 'slides', 'pptx', {'notes': 'fixture'})
        blocked, resume = threading.Event(), threading.Event()

        def render(claim, outline, sources, directory):
            (directory / 'result.pptx').write_bytes(b'partial')
            blocked.set()
            self.assertTrue(resume.wait(8))
            (directory / 'result.pdf').write_bytes(b'not-for-publication')
            return {'file': 'result.pptx', 'preview': 'result.pdf'}

        with patch.object(service, 'sources_for', return_value=[]), \
             patch.object(service, 'generate_json', return_value={}), \
             patch.object(service, 'build_artifact', render):
            self.overlap(job, blocked, resume, cancel=True)
        self.assertEqual(404, self.read(job['id'], 'result.pptx')[0])
        root = service.DATA / 'artifacts' / job['id']
        self.assertEqual([], list(root.rglob('result.*')))
        self.assertEqual([], list(root.glob('attempt-*')))

    def test_failed_render_removes_partial_outputs_and_preserves_checkpoints(self):
        job = service.submit('role', 'broken', 'docx', {'notes': 'fixture'})

        def render(claim, outline, sources, directory):
            (directory / 'result.docx').write_bytes(b'partial')
            raise OSError('render failed')

        with patch.object(service, 'sources_for', return_value=[]), \
             patch.object(service, 'generate_json', return_value={'title': 'saved'}), \
             patch.object(service, 'build_artifact', render):
            self.run_one()
        row = self.row(job['id'])
        self.assertEqual(('failed', 'render failed', '{}'), (row['status'], row['error'], row['result']))
        root = service.DATA / 'artifacts' / job['id']
        self.assertEqual({'sources.json', 'outline.json'}, {p.name for p in root.iterdir()})
        self.assertEqual(404, self.read(job['id'], 'result.docx')[0])

    def test_redelivered_same_lease_cannot_mutate_or_clean_the_committed_workspace(self):
        job = service.submit('role', 'replay', 'docx', {'notes': 'fixture'})
        claimed = service.claim()
        workspaces = []

        def render(claim, outline, sources, directory):
            workspaces.append(directory)
            (directory / 'result.docx').write_text(str(len(workspaces)))
            return {'file': 'result.docx'}

        with patch.object(service, 'sources_for', return_value=[]), \
             patch.object(service, 'generate_json', return_value={}) as generate, \
             patch.object(service, 'build_artifact', render), \
             patch.object(service, 'claim', return_value=claimed):
            self.run_one()
            self.run_one()
        self.assertEqual(1, generate.call_count)
        self.assertEqual((200, b'1'), self.read(job['id'], 'result.docx'))
        self.assertTrue(workspaces[0].exists())
        self.assertFalse(workspaces[1].exists())

    def test_legacy_download_kept_but_invalid_marker_is_not_a_legacy_job(self):
        job = service.submit('role', 'legacy', 'research', {'request': 'fixture'})
        root = service.DATA / 'artifacts' / job['id']
        root.mkdir(parents=True)
        (root / 'research.json').write_bytes(b'old')
        stale = root / ('attempt-1-' + 'a' * 32)
        stale.mkdir()
        (stale / 'research.json').write_bytes(b'unpublished')
        for extra, expected in [({}, (200, b'old')),
                                ({'_artifactSet': None}, (404, b'')),
                                ({'_artifactSet': '.'}, (404, b'')),
                                ({'_artifactSet': 'attempt-1-' + 'a' * 32}, (404, b''))]:
            with self.subTest(extra=extra):
                with service.connection() as db:
                    db.execute("UPDATE jobs SET status='succeeded',attempt=2,result=? WHERE id=?",
                               (json.dumps({'file': 'research.json', **extra}), job['id']))
                self.assertEqual(expected, self.read(job['id'], 'research.json'))

if __name__ == '__main__': unittest.main()
