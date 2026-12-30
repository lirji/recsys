import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import postcss from 'postcss';

const read = (path) => readFileSync(path, 'utf8');
const expected = {
  'editor-width': 720,
  'gap-hint': 4,
  'gap-control': 8,
  'gap-group': 12,
  'gap-section': 16,
  'gap-page': 20,
  'gap-wide': 24,
  'font-caption': 13,
  'font-body': 14,
  'font-section': 16,
  'font-title': 20,
  'control-touch': 40,
  'panel-radius': 14,
  'panel-compact': 8,
  brand: '#2d6cdf',
  'card-shadow': '0 1px 2px rgba(20,40,90,0.04), 0 10px 28px -14px rgba(20,40,90,0.14)',
  heading: '#1f2a44',
  secondary: '#52647d',
  divider: '#dfe6f0',
  surface: '#fff',
};
function check(css) {
  const sheet = postcss.parse(css);
  const vars = {};
  sheet.walkDecls((d) => {
    if (d.prop.startsWith('--')) {
      assert.equal(d.parent.selector, ':root');
      assert.equal(d.parent.parent.type, 'root');
      assert(!(d.prop in vars), d.prop);
      vars[d.prop] = d.value;
    }
    if (
      /\.(page-head|pilot-|obs-|shell-context|shell-main|interest-|action-note|command-|catalog-mobile|cuped-|trace-|feature-|incident-|version-|series-|me-search|me-sample|me-suggestions|me-image-tools)/.test(d.parent.selector) &&
      /^(gap|padding|margin|border-radius|font-size)/.test(d.prop)
    ) {
      assert(!/\d+(px|em|rem)/.test(d.value), d.toString());
      for (const [, key] of d.value.matchAll(/var\(--([\w-]+)/g)) {
        assert(
          key.startsWith(
            d.prop === 'font-size' ? 'font-' : d.prop === 'border-radius' ? 'panel-' : 'gap-',
          ),
          d.toString(),
        );
        assert(Object.hasOwn(expected, key), key);
      }
    }
  });
  for (const [name, value] of Object.entries(expected))
    assert.equal(vars['--' + name], typeof value === 'number' ? value + 'px' : value, name);
  assert.match(css, /\.page-head h1\s*\{[^}]*font-size: var\(--font-title\)/);
}
const css = read('src/index.css');
check(css);
assert.throws(() => check(css.replace('--font-title: 20px', '--font-title: 14px')), /font-title/);
assert.throws(() => check(css + '\n.obs-bad { gap: var(--font-body); }'), /gap/);
assert.match(read('src/main.tsx'), /ConfigProvider.*theme=\{antdTheme\}/);
const theme = read('src/theme/antdTheme.ts');
for (const rule of [
  'colorPrimary: BRAND',
  'colorTextSecondary: TEXT.secondary',
  'controlHeight: LAYOUT.control',
])
  assert(theme.includes(rule), rule);
const source = read('src/theme/tokens.ts');
for (const role of [
  "secondary: '#52647d'",
  "heading: '#1f2a44'",
  "cardBorder: '#dfe6f0'",
  'control: 32',
  'touch: 40',
  `BRAND = '${expected.brand}'`,
  `cardShadow: '${expected['card-shadow']}'`,
])
  assert(source.includes(role), role);
console.log('主题映射、布局令牌和两个反例通过');
