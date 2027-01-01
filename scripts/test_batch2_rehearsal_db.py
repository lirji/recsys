"""独占预演进程和分片地址的离线反例。"""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock

from check_rank_rehearsal import Lab, private_shards


class RehearsalDatabaseTest(unittest.TestCase):
    def test_shards_never_use_default_server(self):
        for port in (5432, 0, 65536, '5432', None, True):
            with self.assertRaises(ValueError):
                private_shards(port)
        self.assertEqual(private_shards(49321), {
            'PG_JDBC_URL': 'jdbc:postgresql://127.0.0.1:49321/rehearsal_ds0',
            'PG_DS1_JDBC_URL': 'jdbc:postgresql://127.0.0.1:49321/rehearsal_ds1'})

    def test_owner_before_restore_and_restart(self):
        lab = Lab.__new__(Lab)
        db = Mock(pid=123)
        db.poll.return_value = None
        lab.nodes = {'db': db}
        lab.pg = dict(PGHOST='127.0.0.1', PGPORT='49321')
        lab.ports = dict(db=49321)
        with tempfile.TemporaryDirectory() as folder:
            lab.work = Path(folder)
            pg = lab.work/'pg'
            pg.mkdir()
            pid = pg/'postmaster.pid'
            for proc, data, port in [(124, pg, 49321), (123, folder, 49321), (123, pg, 5432)]:
                pid.write_text(f'{proc}\n{data}\n1\n{port}\n')
                with self.assertRaises(ValueError):
                    lab.verify_local_db()
            pid.write_text(f'123\n{pg}\n1\n49321\n')
            lab.verify_local_db()
            db.poll.return_value = 0
            with self.assertRaises(ValueError):
                lab.verify_local_db()
