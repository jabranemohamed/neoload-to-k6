import http from 'k6/http';
import { check, group, sleep } from 'k6';

// === Server base URLs ===
const BASE_URL = __ENV.BASE_URL || 'https://api.ecommerce-demo.com';

// === Variables ===
const username = __ENV.USERNAME || 'demo_user';
const password = __ENV.PASSWORD || 'demo_pass';
const searchTerm = __ENV.SEARCHTERM || 'laptop';
function random_quantity() { return Math.floor(Math.random() * (5 - 1 + 1)) + 1; }

export const options = {
  scenarios: {
    buyers: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '10m', target: 50 },
      ],
    },
  },
  thresholds: {
    'http_req_duration': ['<500'],
    'http_req_duration': ['<1000'],
    'http_req_failed': ['rate<0.02'],
  },
};

export default function () {
  let ctx = {};
  http.cookieJar().clear(); // Session reset ON
  group('01 - Login', function () {
    // POST Login
    const res1 = http.post('https://api.ecommerce-demo.com/api/v2/auth/login', `{"username":"${username}","password":"${password}","rememberMe":true}`, { headers: { 'Content-Type': 'application/json', 'Accept': 'application/json', 'X-Client-Version': '2.0', 'Authorization': 'Basic YXBpdXNlcjoke0FQSV9QQVNTV09SRH0=' }, tags: { name: 'POST Login' } });

    // Extract dynamic values
    ctx.authToken = res1.json('data.accessToken') || 'NO_TOKEN';
    ctx.refreshToken = res1.json('data.refreshToken') || null;
    ctx.userId = res1.json('data.user.id') || null;
    // Regex extraction: cart_id=([a-f0-9-]+)
    let cartIdMatch = res1.body.match(/cart_id=([a-f0-9-]+)/);
    ctx.cartId = cartIdMatch ? (cartIdMatch[1] || cartIdMatch[0]) : null;

    check(res1, {
      'POST Login - status is 200': (r) => r.status === 200,
      'POST Login - json $.data.accessToken exists': (r) => r.json('data.accessToken') !== undefined && r.json('data.accessToken') !== null,
      'POST Login - body contains \'accessToken\'': (r) => r.body.includes('accessToken')
    });

    sleep(2); // 2s
  }
  );

  group('02 - Search Products', function () {
    // GET Search
    const res2 = http.get(`https://api.ecommerce-demo.com/api/v2/products/search?q=${searchTerm}&page=1&limit=20`, { headers: { 'Authorization': `Bearer ${ctx.authToken}` }, tags: { name: 'GET Search' } });

    // Extract dynamic values
    ctx.firstProductId = res2.json('data.results.0.id') || '0';
    ctx.firstProductName = res2.json('data.results.0.name') || null;
    ctx.totalResults = res2.json('data.pagination.total') || null;

    check(res2, {
      'GET Search - status is 200': (r) => r.status === 200,
      'GET Search - json $.data.results exists': (r) => r.json('data.results') === 'results' || JSON.stringify(r.json('data.results')).includes('results')
    });

    sleep(1); // 1s
  }
  );

  group('03 - View Product', function () {
    // GET Product Detail
    const res3 = http.get(`https://api.ecommerce-demo.com/api/v2/products/${ctx.firstProductId}`, { headers: { 'Authorization': `Bearer ${ctx.authToken}` }, tags: { name: 'GET Product Detail' } });

    // Extract dynamic values
    ctx.productPrice = res3.json('data.price') || null;
    ctx.productSku = res3.json('data.sku') || null;

    check(res3, {
      'GET Product Detail - status is 200': (r) => r.status === 200,
      'GET Product Detail - json $.data.id exists': (r) => r.json('data.id') !== undefined && r.json('data.id') !== null
    });

    sleep(3); // 3s
  }
  );

  group('04 - Add to Cart', function () {
    // POST Add to Cart
    const res4 = http.post(`https://api.ecommerce-demo.com/api/v2/cart/${ctx.cartId}/items`, `{"productId":"${ctx.firstProductId}","quantity":${random_quantity()},"sku":"${ctx.productSku}"}`, { headers: { 'Authorization': `Bearer ${ctx.authToken}`, 'Content-Type': 'application/json' }, tags: { name: 'POST Add to Cart' } });

    check(res4, {
      'POST Add to Cart - status is 201': (r) => r.status === 201,
      'POST Add to Cart - body contains \'itemId\'': (r) => r.body.includes('itemId')
    });

    sleep(0.50); // 500ms
  }
  );

  group('05 - Checkout', function () {
    // POST Checkout
    const res5 = http.post('https://api.ecommerce-demo.com/api/v2/checkout', `{"cartId":"${ctx.cartId}","paymentMethod":"credit_card","shippingAddress":{"street":"123 Main St","city":"Paris","zip":"75001"}}`, { headers: { 'Authorization': `Bearer ${ctx.authToken}`, 'Content-Type': 'application/json' }, tags: { name: 'POST Checkout' } });

    // Extract dynamic values
    ctx.orderId = res5.json('data.orderId') || null;

    check(res5, {
      'POST Checkout - status is 200': (r) => r.status === 200,
      'POST Checkout - json $.data.orderId exists': (r) => r.json('data.orderId') !== undefined && r.json('data.orderId') !== null,
      'POST Checkout - body contains \'orderId\'': (r) => r.body.includes('orderId')
    });
  }
  );
}
