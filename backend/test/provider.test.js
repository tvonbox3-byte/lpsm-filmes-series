import test from 'node:test';
import assert from 'node:assert/strict';
import { normalizeSource, providerGet } from '../src/provider.js';
import { catalogFor } from '../src/m3u.js';

test('link M3U Plus preserva caracteres codificados', () => {
  assert.equal(normalizeSource('https://example.test/get.php?username=u\\&password=A%26B&amp;output=hls'),
    'https://example.test/get.php?username=u&password=A%26B&output=hls');
});
test('sessão isolada, redirecionamento e catálogo misto', async t => {
  t.mock.method(globalThis,'fetch',async (url,opt) => {
    if (url.pathname === '/list') {
      assert.equal(opt.headers.get('cookie'),'sid=demo');
      return new Response('#EXTM3U\n#EXTINF:-1 group-title="Filmes",Filme\nhttps://example.test/movie/1.mp4\n#EXTINF:-1 group-title="Series",Show S01E02\nhttps://example.test/series/2.mp4\n');
    }
    assert.equal(opt.headers.get('cookie'),null);
    return new Response(null,{status:302,headers:{location:'/list','set-cookie':'sid=demo; Path=/; Secure'}});
  });
  for (const suffix of ['a','b']) {
    const result = await catalogFor('https://example.test/' + suffix,true);
    assert.ok(result.movieCategories.length && result.seriesCategories.length);
  }
});
test('não repassar sessão a outro domínio e informar 403',async t => {
  t.mock.method(globalThis,'fetch',async (url,opt) => {
    if (url.host === 'a.test') return new Response(null,{status:302,headers:{location:'https://b.test/list','set-cookie':'sid=demo'}});
    assert.equal(opt.headers.get('cookie'),null);
    assert.equal(opt.headers.get('authorization'),null);
    return new Response(null,{status:403});
  });
  await assert.rejects(providerGet('https://a.test/', {headers:{authorization:'demo'}}),{providerStatus:403});
});
