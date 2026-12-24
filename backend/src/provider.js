export function normalizeSource(value) {
  const raw = String(value || '').trim();
  if (!/\/get\.php\?/i.test(raw)) return raw;
  return raw.replace(/(?:\\&|&amp;)(?=(?:username|password|type|output)=)/gi, '&');
}

export async function providerGet(address, options) {
  let url = new URL(address);
  let headers = new Headers(options.headers);
  const cookies = new Map();
  for (let step = 0; step <= 8; step++) {
    const request = new Headers(headers);
    const values = [...cookies.values()].filter(c => url.pathname === c.path ||
      url.pathname.startsWith(c.path.endsWith('/') ? c.path : c.path + '/'));
    if (values.length) request.set('cookie', values.map(c => c.pair).join('; '));
    const response = await fetch(url, { ...options, headers: request, redirect: 'manual' });
    if (response.ok) return response;
    await response.body?.cancel();
    if (![301,302,303,307,308].includes(response.status)) {
      throw Object.assign(new Error('Fornecedor HTTP ' + response.status), { providerStatus: response.status });
    }
    const location = response.headers.get('location');
    if (!location) throw new Error('Redirecionamento sem destino');
    const next = new URL(location, url);
    if (!/^https?:$/.test(next.protocol) || (url.protocol === 'https:' && next.protocol !== 'https:'))
      throw new Error('Redirecionamento inválido');
    if (next.origin !== url.origin) {
      cookies.clear();
      headers = new Headers({accept: headers.get('accept') || '*/*', 'user-agent': 'LPSM-VOD/1.8.21'});
    } else {
      for (const line of response.headers.getSetCookie()) {
        const [pair, ...attributes] = line.split(';').map(s => s.trim());
        const name = pair.split('=')[0];
        const attr = Object.fromEntries(attributes.map(s => {
          const [k, ...v] = s.split('=');
          return [k.toLowerCase(), v.join('=')];
        }));
        if (!name || !pair.includes('=') || ('secure' in attr && !url.protocol.startsWith('https'))) continue;
        if (attr.domain && attr.domain.replace(/^\./,'').toLowerCase() !== url.hostname) continue;
        const path = attr.path?.startsWith('/') ? attr.path : url.pathname.slice(0, url.pathname.lastIndexOf('/')) || '/';
        const key = name + ':' + path;
        if (Number(attr['max-age']) <= 0 || Date.parse(attr.expires) <= Date.now()) cookies.delete(key);
        else cookies.set(key, {pair, path});
      }
    }
    url = next;
  }
  throw new Error('Redirecionamentos demais');
}
