from copy import deepcopy
from hashlib import sha256
import unittest

from batch2_recovery import audit, digest, prefix
from test_recovery_evidence import fixture


def expanded():
    doc = fixture()
    del doc['approvedTargets']
    for mode, run in doc['runs'].items():
        run['runId'] = mode+'-run'
        account = run['accounts'][0]
        account.update(account=mode, openingCharged=300, openingHeld=600, charged=600, limit=900)
        rows, ledger = [], []
        for family in ('CPM', 'CPC', 'CPA'):
            for before, after in [('CAPTURED','CAPTURED'), ('WAITING','CAPTURED'), ('HELD','RELEASED')]:
                key = mode+family+before
                row = dict(run['obligations'][0], qualification=key, account=mode, family=family,
                           receipt='r-'+key, before=before, after=after)
                rows.append(row)
                if after == 'CAPTURED':
                    ledger.append(dict(run['ledger'][0], **row, event='e-'+key, sha256=sha256(key.encode()).hexdigest()))
        run.update(ledger=ledger, obligations=rows, copies=[])
        for stage in ('outboxPublished','inbox','projection'):
            run[stage] = [r['event'] for r in ledger]
            run['copies'].extend(dict(event=r['event'], stage=stage, copy='1', sha256=r['sha256']) for r in ledger)
    for domain, src in doc['sources'].items():
        rows = [dict(key=domain, mode=m, fields=dict(count=1)) for m in doc['runs']]
        journal = [dict(seq=i+1, mode=m, commitId=str(i), atMs=doc['faultMs']-4+i, recoverable=i!=2)
                   for i, m in enumerate(list(doc['runs'])*2)]
        src.update(journal=journal, expected=rows, restored=deepcopy(rows[::-1]),
                   expectedDigest=digest(rows), restoredDigest=digest(rows), **prefix(journal,doc['faultMs']))
    return doc


class RestoreTest(unittest.TestCase):
    def test_hole_is_not_a_suffix(self):
        result = audit(expanded())
        self.assertFalse(result['switchAuthorized'])
        self.assertIsNone(result['withinTargets'])
        domain = result['sources']['billing']
        self.assertEqual(2, domain['lostRows'])
        self.assertEqual(1, domain['byMode']['in-process']['lostRows'])
        self.assertEqual(0, domain['byMode']['grpc']['lostRows'])

    def test_one_host_can_miss_shared_target(self):
        doc = expanded()
        doc['approvedTargets'] = fixture()['approvedTargets']
        for src in doc['sources'].values():
            src['journal'][0]['atMs'] -= 100
        for t in doc['approvedTargets']['sources'].values():
            t.update(rpoMs=10, lostRows=2)
        result = audit(doc)
        self.assertFalse(result['withinTargets'])
        self.assertTrue(result['sources']['billing']['byMode']['grpc']['withinTargets'])

    def test_changed_copy_and_gaps(self):
        for fault in ('copy','sequence','prefix','restore','mode','run'):
            doc = expanded()
            src = doc['sources']['features']
            run = doc['runs']['grpc']
            if fault == 'copy':
                run['copies'].append(dict(run['copies'][0], copy='2', sha256='a'*64))
            elif fault == 'sequence':
                src['journal'][-1]['seq'] = 6
            elif fault == 'prefix':
                src['continuousRows'] += 1
            elif fault == 'restore':
                src['restored'][0]['fields']['count'] = 2
            elif fault == 'mode':
                src['expected'].pop()
            else:
                run['runId'] = doc['runs']['in-process']['runId']
            with self.subTest(fault=fault), self.assertRaises(ValueError):
                audit(doc)


if __name__ == '__main__':
    unittest.main()
