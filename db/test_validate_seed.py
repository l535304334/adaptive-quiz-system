import copy
import json
from pathlib import Path
import unittest

from validate_seed import SeedError, content_sha256, prepare_import, validate


class SeedTest(unittest.TestCase):
    def setUp(self):
        self.seed = json.loads((Path(__file__).parent / 'seeds/demo-v1.json').read_text(encoding='utf-8'))
        for question in self.seed['questions']:
            question['reviewStatus'] = 'DRAFT'
        self.reviews = {'schemaVersion': 1, 'reviews': []}

    def test_draft_can_be_checked_but_cannot_be_released(self):
        result = validate(self.seed, self.reviews)
        self.assertEqual((4, 0), (result['total'], result['approved']))
        with self.assertRaisesRegex(SeedError, 'human review'):
            validate(self.seed, self.reviews, require_approved=True)

    def test_duplicate_question_code_is_rejected(self):
        self.seed['questions'].append(copy.deepcopy(self.seed['questions'][0]))
        with self.assertRaisesRegex(SeedError, 'duplicate code'):
            validate(self.seed, self.reviews)

    def test_missing_or_unknown_answer_is_rejected(self):
        self.seed['questions'][0]['answer'] = ['Z']
        with self.assertRaisesRegex(SeedError, 'answer'):
            validate(self.seed, self.reviews)
        del self.seed['questions'][0]['answer']
        with self.assertRaisesRegex(SeedError, 'field answer'):
            validate(self.seed, self.reviews)

    def test_option_key_whose_submission_exceeds_api_cap_is_rejected(self):
        question = self.seed['questions'][0]
        oversized = 'X' * 65535
        question['options'][0]['key'] = oversized
        question['answer'] = [oversized]
        with self.assertRaisesRegex(SeedError, 'submission size'):
            validate(self.seed, self.reviews)

    def test_review_is_bound_to_version_and_content(self):
        q = self.seed['questions'][0]
        q['reviewStatus'] = 'APPROVED'
        self.reviews['reviews'] = [{
            'reviewId': 'review-fixture', 'code': q['code'], 'revision': q['revision'],
            'contentSha256': content_sha256(q), 'reviewer': 'fixture',
            'reviewedAt': '2026-11-29T05:00:00Z', 'answerChecked': True,
            'explanationChecked': True, 'sourceChecked': True, 'decision': 'PASS',
        }]
        self.assertEqual(1, validate(self.seed, self.reviews)['approved'])
        q['explanation'] += ' changed'
        with self.assertRaisesRegex(SeedError, 'content digest'):
            validate(self.seed, self.reviews)

    def test_import_payload_contains_only_independently_reviewed_question_versions(self):
        with self.assertRaisesRegex(SeedError, 'human review'):
            prepare_import(self.seed, self.reviews)
        for index, question in enumerate(self.seed['questions']):
            question['reviewStatus'] = 'APPROVED'
            self.reviews['reviews'].append({
                'reviewId': f'review-{index}', 'code': question['code'], 'revision': question['revision'],
                'contentSha256': content_sha256(question), 'reviewer': 'fixture',
                'reviewedAt': '2026-11-29T05:00:00Z', 'answerChecked': True,
                'explanationChecked': True, 'sourceChecked': True, 'decision': 'PASS',
            })
        batch = prepare_import(self.seed, self.reviews)
        self.assertEqual('validated-demo-v1', batch['format'])
        self.assertEqual(4, len(batch['questions']))
        self.assertFalse(batch['questions'][2]['answer'])
        self.assertEqual('review-2', batch['questions'][2]['reviewRef'])
        self.assertNotIn('reviewer', batch['questions'][2])

    def test_formal_export_requires_full_coverage_and_exact_human_reviews(self):
        formal = {'schemaVersion': 1, 'kind': 'formal', 'questions': []}
        templates = {question['type']: question for question in self.seed['questions']}
        types = ('SINGLE', 'SINGLE', 'SINGLE', 'MULTIPLE', 'TRUE_FALSE')
        for chapter in range(1, 9):
            for difficulty in ('EASY', 'MEDIUM', 'HARD'):
                for index, question_type in enumerate(types):
                    question = copy.deepcopy(templates[question_type])
                    code = f'FORMAL_DS{chapter:02d}_{difficulty[0]}{index + 1:02d}'
                    question.update(code=code, chapterCode=f'DS{chapter:02d}', difficulty=difficulty,
                                    stem=f'Synthetic coverage case {code}')
                    formal['questions'].append(question)
        result = validate(formal, self.reviews)
        self.assertEqual((120, 0, 24), (result['total'], result['approved'], len(result['distribution'])))
        with self.assertRaisesRegex(SeedError, 'human review'):
            prepare_import(formal, self.reviews)
        for question in formal['questions']:
            question['reviewStatus'] = 'APPROVED'
            self.reviews['reviews'].append({
                'reviewId': f"review-{question['code']}", 'code': question['code'], 'revision': question['revision'],
                'contentSha256': content_sha256(question), 'reviewer': 'fixture',
                'reviewedAt': '2026-11-29T05:00:00Z', 'answerChecked': True, 'explanationChecked': True,
                'sourceChecked': True, 'decision': 'PASS',
            })
        batch = prepare_import(formal, self.reviews)
        self.assertEqual(('validated-formal-v1', 120), (batch['format'], len(batch['questions'])))
        changed = copy.deepcopy(formal)
        question = changed['questions'][3]
        question.update(type='SINGLE', answer=question['answer'][:1])
        changed_reviews = copy.deepcopy(self.reviews)
        changed_reviews['reviews'][3]['contentSha256'] = content_sha256(question)
        with self.assertRaisesRegex(SeedError, 'question type counts'):
            prepare_import(changed, changed_reviews)
        formal['questions'].pop()
        with self.assertRaisesRegex(SeedError, 'formal seed requires'):
            prepare_import(formal, self.reviews)


if __name__ == '__main__':
    unittest.main()
