"""仅检验专项离线判定，不把合成样本记为实登。"""

import unittest
from pathlib import Path
from unittest.mock import patch

import batch2_identity as identity

RUN = '0caaa242-3cff-431b-9186-d27631c91b05'


def fixture(case):
    hosts = []
    sessions = []
    for i, org in enumerate(identity.ORGS):
        ids = [str(i * 5 + n) * 64 for n in range(5)]
        hosts.append(
            {
                'organization': org,
                'owner': identity.owner(RUN, case, org),
                'scope': str(i),
                'client': 'client-org-' + org,
                'database': 'casdoor',
                'issuerPort': 8001 + i,
                'network': ids[0],
                'business': ids[1],
                'spice': ids[2],
                'containers': {'issuer': ids[3], 'pg': ids[4]},
                'systemId': str(i),
                'businessSystemId': str(2 + i),
            }
        )
        for j, role in enumerate(identity.ROLES):
            group = None if j < 2 else 'admins' if j == 2 else 'advertisers'
            sessions.append(
                {'org': org, 'role': role, 'sid': False, 'group': group, 'challenge': chr(65 + i * 7 + j) * 43}
            )
            if not j:
                sessions[-1]['otherChallenge'] = str(i) * 43
    counts = [0, 0]

    def make(phase):
        rows = []
        for i, org in enumerate(identity.ORGS):
            for role, action, view, obj, code, layer, delta in identity.probe_plan(phase):
                before = counts.copy()
                counts[i] += delta
                rows.append(
                    {
                        'org': org,
                        'role': role,
                        'action': action,
                        'view': view,
                        'object': obj,
                        'code': code,
                        'layer': layer,
                        'payload': 'local' if code == 200 else 'none',
                        'before': before,
                        'after': counts.copy(),
                    }
                )
        return rows

    def row(stage, **data):
        return {'stage': stage, 'binding': {'case': case, 'runId': RUN}, 'data': dict(target='0/1', **data)}

    result = [row('ready', hosts=hosts, logins=sessions, before=make('before') if case == 'revoke' else [])]
    if case == 'two-org':
        result.append(row('observed', matrix=make('matrix')))
    else:
        result.extend(
            [
                row('fault', authority=[[False] * 6] * 2, fault='revoke', effective=True),
                row('observed', matrix=make('revoked'), outage=make('offline')),
                row('disabled', authority=[[True] * 6] * 2, effective=False),
                row('recovered', healthy=True, after=make('after')),
            ]
        )
    return result


class IdentityTest(unittest.TestCase):
    def verify(self, rows, expected='FAIL'):
        spec = identity.SCENARIOS['14/' + rows[0]['binding']['case']]
        self.assertEqual(expected, identity.verify_case(spec, rows)[0])

    def test_both_cases(self):
        for case in ('two-org', 'revoke'):
            self.verify(fixture(case), 'PASS')

    def test_ownership_and_replayed_challenge(self):
        for field in (
            'systemId',
            'businessSystemId',
            'network',
            'owner',
            'client',
            'scope',
            'issuerPort',
            'spice',
        ):
            rows = fixture('two-org')
            a, b = rows[0]['data']['hosts']
            b[field] = a[field]
            self.verify(rows)
        rows = fixture('two-org')
        logins = rows[0]['data']['logins']
        logins[-1]['challenge'] = logins[0]['challenge']
        self.verify(rows)

    def test_no_foreign_writes_or_leaks(self):
        for bad in ({'payload': 'local'}, {'layer': 'service'}, {'code': 200}, {'after': [1, 0]}):
            rows = fixture('two-org')
            next(r for r in rows[1]['data']['matrix'] if r['view'] == 'foreign').update(bad)
            self.verify(rows)

    def test_revoke_no_shortcuts(self):
        for index, field in (
            (0, 'before'),
            (1, 'authority'),
            (2, 'outage'),
            (2, 'matrix'),
            (3, 'authority'),
            (4, 'after'),
        ):
            rows = fixture('revoke')
            rows[index]['data'][field].pop()
            self.verify(rows)
        rows = fixture('revoke')
        rows[2]['data']['outage'][0]['code'] = 403
        self.verify(rows)

    def test_unavailable_inputs_block_before_start(self):
        seen = []
        identity.run_case('14/two-org', Path('/'), {'m2': '.'}, lambda k, d: seen.append((k, d)))
        self.assertEqual([('blocked', {'reason': 'IDENTITY_BUILD_INPUTS_MISSING'})], seen)

    @patch.object(identity, 'run', return_value='')
    def test_interrupt_before_first_observation(self, command):
        self.assertEqual(
            [], identity.remaining_case({'runId': RUN}, [{'binding': {'case': 'two-org'}, 'data': {}}])
        )
        for org in identity.ORGS:
            self.assertIn(identity.owner(RUN, 'two-org', org), str(command.call_args_list))


if __name__ == '__main__':
    unittest.main()
