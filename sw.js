// ตัวช่วยให้ติดตั้งเป็นแอพได้ (ดึงข้อมูลจากอินเทอร์เน็ตตามปกติ)
self.addEventListener('install', e => self.skipWaiting());
self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));
self.addEventListener('fetch', e => {});
