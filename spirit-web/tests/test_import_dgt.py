"""Smoke test for official DATEX II connector and power fields."""
from pathlib import Path
from tempfile import TemporaryDirectory
import runpy
import unittest

read_stations = runpy.run_path(
    str(Path(__file__).resolve().parents[1] / 'tools/import-dgt.py')
)['records']


class DgtImportTests(unittest.TestCase):
    def test_only_fast_ccs_points_enter_the_catalogue(self):
        site = '''
          <energyInfrastructureSite>
            <name><value>Station test</value></name>
            <locationReference><latitude>43.2</latitude><longitude>-3</longitude></locationReference>
            <operator><name><value>Opérateur</value></name></operator>
            <connector><connectorType>{connector}</connectorType><maxPowerAtSocket>{power}</maxPowerAtSocket></connector>
          </energyInfrastructureSite>'''
        data = '<sites>' + ''.join(site.format(connector=c, power=p) for c, p in [
            ('iec62196T2COMBO', 150000), ('iec62196T2COMBO', 22000), ('iec62196T2', 150000)
        ]) + '</sites>'
        with TemporaryDirectory() as directory:
            path = Path(directory) / 'test.xml'
            path.write_text(data)
            result = list(read_stations(path))
        self.assertEqual(len(result), 1)
        self.assertEqual(result[0]['power'], 150)
        self.assertEqual(result[0]['point'], [-3, 43.2])
        self.assertEqual(result[0]['country'], 'ES')


if __name__ == '__main__':
    unittest.main()
