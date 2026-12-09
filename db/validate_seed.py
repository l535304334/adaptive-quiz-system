"""Validate local UTF-8 seed and human-review JSON without connecting to a database."""
import argparse
from collections import Counter
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import sys


CHAPTERS = {f'DS{i:02d}' for i in range(1, 9)}
LEVELS = {'EASY', 'MEDIUM', 'HARD'}
TYPES = {'SINGLE', 'MULTIPLE', 'TRUE_FALSE'}
FORMAL_TYPE_COUNTS = {'SINGLE': 72, 'MULTIPLE': 24, 'TRUE_FALSE': 24}
CODE = re.compile(r'[A-Za-z0-9_-]{1,64}')
OPTION_CODE = re.compile(r'[A-Za-z0-9_-]+')
SHA256 = re.compile(r'[a-f0-9]{64}')
MAX_ANSWER_REQUEST_BYTES = 65536
QUESTION_FIELDS = {'code', 'revision', 'chapterCode', 'difficulty', 'type', 'stem', 'options',
                   'answer', 'explanation', 'sourceRef', 'reviewStatus'}
REVIEW_FIELDS = {'reviewId', 'code', 'revision', 'contentSha256', 'reviewer', 'reviewedAt',
                 'answerChecked', 'explanationChecked', 'sourceChecked', 'decision'}


class SeedError(ValueError):
    pass


def fields(value, expected, label):
    if not isinstance(value, dict):
        raise SeedError(f'{label}: expected object')
    missing = expected - value.keys()
    if missing:
        raise SeedError(f'{label}: missing field {min(missing)}')
    extra = value.keys() - expected
    if extra:
        raise SeedError(f'{label}: unknown field {min(extra)}')


def text(value, label, limit=65535):
    if not isinstance(value, str) or not value.strip():
        raise SeedError(f'{label}: expected nonempty text')
    size = len(value.encode('utf-8')) if limit == 65535 else len(value)
    if size > limit:
        raise SeedError(f'{label}: length exceeds {limit}')
    return value


def revision(value):
    if type(value) is not int or not 0 < value <= 2147483647:
        raise SeedError('revision must be a positive V1 integer')
    return value


def choice(value, allowed, label):
    if not isinstance(value, str) or value not in allowed:
        raise SeedError(f'{label}: unrecognized value')
    return value


def content_sha256(question):
    content = {key: question[key] for key in QUESTION_FIELDS - {'reviewStatus'}}
    canonical = json.dumps(content, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(canonical.encode('utf-8')).hexdigest()


def check_question(question):
    fields(question, QUESTION_FIELDS, 'question')
    code = text(question['code'], 'question code', 64)
    if not CODE.fullmatch(code):
        raise SeedError('question code must use stable ASCII characters')
    revision(question['revision'])
    choice(question['chapterCode'], CHAPTERS, code + ' chapter')
    choice(question['difficulty'], LEVELS, code + ' difficulty')
    question_type = choice(question['type'], TYPES, code + ' type')
    choice(question['reviewStatus'], {'DRAFT', 'APPROVED', 'DISABLED'}, code + ' reviewStatus')
    text(question['stem'], code + ' stem')
    text(question['explanation'], code + ' explanation')
    text(question['sourceRef'], code + ' sourceRef', 255)
    options = question['options']
    if not isinstance(options, list) or len(options) < 2:
        raise SeedError(code + ' requires at least two options')
    keys = set()
    for option in options:
        fields(option, {'key', 'text'}, code + ' option')
        key = text(option['key'], code + ' option key')
        text(option['text'], code + ' option text')
        if not OPTION_CODE.fullmatch(key) or key in keys:
            raise SeedError(code + ' has an invalid or duplicate option key')
        keys.add(key)
    answer = question['answer']
    if question_type == 'TRUE_FALSE':
        if type(answer) is not bool or keys != {'true', 'false'}:
            raise SeedError(code + ' requires boolean answer and true/false options')
    elif (not isinstance(answer, list) or not answer or any(not isinstance(key, str) or key not in keys for key in answer)
          or len(set(answer)) != len(answer) or question_type == 'SINGLE' and len(answer) != 1):
        raise SeedError(code + ' has an invalid answer for its options')
    if question_type != 'TRUE_FALSE':
        longest_selection = [max(keys, key=len)] if question_type == 'SINGLE' else sorted(keys)
        payload = json.dumps({'selectedKeys': longest_selection}, separators=(',', ':')).encode('ascii')
        if len(payload) > MAX_ANSWER_REQUEST_BYTES:
            raise SeedError(code + ' exceeds the permitted answer submission size')
    return code


def index_reviews(document):
    fields(document, {'schemaVersion', 'reviews'}, 'review file')
    if type(document['schemaVersion']) is not int or document['schemaVersion'] != 1 or not isinstance(document['reviews'], list):
        raise SeedError('expected version 1 review list')
    by_version = {}
    references = set()
    for review in document['reviews']:
        fields(review, REVIEW_FIELDS, 'review')
        code = text(review['code'], 'review code', 64)
        key = code, revision(review['revision'])
        reference = text(review['reviewId'], 'review ID', 255)
        text(review['reviewer'], 'reviewer alias', 255)
        instant = text(review['reviewedAt'], 'reviewedAt', 40)
        if not instant.endswith('Z') or 'T' not in instant:
            raise SeedError('reviewedAt must be an ISO timestamp in UTC')
        try:
            datetime.fromisoformat(instant)
        except ValueError as invalid:
            raise SeedError('reviewedAt must be an ISO timestamp in UTC') from invalid
        if not SHA256.fullmatch(text(review['contentSha256'], 'content digest', 64)):
            raise SeedError('invalid review content digest')
        choice(review['decision'], {'PASS', 'REJECT'}, 'review decision')
        if any(type(review[name]) is not bool for name in ('answerChecked', 'explanationChecked', 'sourceChecked')):
            raise SeedError('each review check must be boolean')
        if not CODE.fullmatch(code) or key in by_version or reference in references:
            raise SeedError('invalid review code or duplicate review ID or version')
        by_version[key] = review
        references.add(reference)
    return by_version


def validate(seed, review_file, *, require_approved=False):
    fields(seed, {'schemaVersion', 'kind', 'questions'}, 'seed')
    if type(seed['schemaVersion']) is not int or seed['schemaVersion'] != 1 or not isinstance(seed['questions'], list):
        raise SeedError('expected version 1 question list')
    kind = choice(seed['kind'], {'demo', 'formal'}, 'seed kind')
    by_version = index_reviews(review_file)
    digests = {}
    distribution = Counter()
    type_counts = Counter()
    approved = 0
    for question in seed['questions']:
        code = check_question(question)
        if code in digests:
            raise SeedError(f'{code}: duplicate code')
        digest = content_sha256(question)
        digests[code] = digest
        distribution[(question['chapterCode'], question['difficulty'])] += 1
        type_counts[question['type']] += 1
        if question['reviewStatus'] == 'APPROVED':
            review = by_version.get((code, question['revision']))
            if not review or review['decision'] != 'PASS' or not all(
                    review[name] for name in ('answerChecked', 'explanationChecked', 'sourceChecked')):
                raise SeedError(f'{code}: passing human review required for this version')
            if review['contentSha256'] != digest:
                raise SeedError(f'{code}: content digest differs from reviewed content')
            approved += 1
    if kind == 'demo' and (any(chapter not in {'DS01', 'DS02'} or level != 'MEDIUM' for chapter, level in distribution)
                           or any(distribution[(chapter, 'MEDIUM')] < 2 for chapter in ('DS01', 'DS02'))
                           or type_counts.keys() != TYPES):
        raise SeedError('demo requires both chapters, at least two medium questions each, and all three types')
    if kind == 'formal' and distribution != Counter({(chapter, level): 5 for chapter in CHAPTERS for level in LEVELS}):
        raise SeedError('formal seed requires 8 chapters × 3 levels × 5 questions')
    if kind == 'formal' and type_counts != FORMAL_TYPE_COUNTS:
        raise SeedError('formal question type counts must be SINGLE=72, MULTIPLE=24, TRUE_FALSE=24')
    if require_approved and approved != len(digests):
        raise SeedError(f'human review required: {approved}/{len(digests)} approved')
    return {
        'kind': kind, 'total': len(digests), 'approved': approved,
        'distribution': {f'{chapter}/{level}': count for (chapter, level), count in sorted(distribution.items())},
        'contentSha256': digests,
    }


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise SeedError(f'duplicate JSON field: {key}')
        result[key] = value
    return result


def prepare_import(seed, review_file):
    validate(seed, review_file, require_approved=True)
    reviews = index_reviews(review_file)
    return {
        'format': f"validated-{seed['kind']}-v1",
        'questions': [
            {**question, 'reviewRef': reviews[(question['code'], question['revision'])]['reviewId']}
            for question in seed['questions']
        ],
    }


def load_json(path):
    return json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=unique_object)


def chapter_drafts(directory):
    questions = []
    for chapter in sorted(CHAPTERS):
        batch = load_json(directory / f'{chapter}.json')
        if not isinstance(batch, list) or any(not isinstance(q, dict) or q.get('chapterCode') != chapter for q in batch):
            raise SeedError(f'{chapter}: chapter file must contain only its own question objects')
        questions.extend(batch)
    return {'schemaVersion': 1, 'kind': 'formal', 'questions': questions}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--seed', type=Path)
    source.add_argument('--chapter-drafts', type=Path, help='directory containing DS01.json through DS08.json')
    parser.add_argument('--reviews', required=True, type=Path)
    parser.add_argument('--require-approved', action='store_true')
    parser.add_argument('--export-import', type=Path, help='write a new approved, version-bound publication payload')
    options = parser.parse_args()
    try:
        seed = load_json(options.seed) if options.seed is not None else chapter_drafts(options.chapter_drafts)
        review_file = load_json(options.reviews)
        report = validate(seed, review_file, require_approved=options.require_approved)
        if options.export_import:
            payload = prepare_import(seed, review_file)
            content = (json.dumps(payload, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
            with options.export_import.open('xb') as stream:
                stream.write(content)
            report['importSha256'] = hashlib.sha256(content).hexdigest()
    except (OSError, ValueError) as invalid:
        print(f'Seed validation failed: {invalid}', file=sys.stderr)
        return 2
    print(json.dumps(report, indent=2))
    return 0


if __name__ == '__main__':
    sys.exit(main())
