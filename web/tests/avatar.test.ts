import assert from 'node:assert/strict';
import { test } from 'node:test';
import { avatarKey, readAvatar, saveAvatar } from '../src/avatar.ts';

test('头像按服务与成员隔离，退出只忘记当前身份，旧服务不能误用其他头像', () => {
  const data = new Map();
  const device = new EventTarget();
  globalThis.dispatchEvent = device.dispatchEvent.bind(device);
  globalThis.localStorage = { getItem: (k) => data.get(k), setItem: (k, v) => data.set(k, v), removeItem: (k) => data.delete(k) };
  const user = (server_id, id) => ({ authenticated: true, server_id, user: { id } });
  const keys = [user('a', 1), user('a', 2), user('b', 1)].map(avatarKey);
  keys.forEach((key, i) => assert.ok(saveAvatar(key, String(i))));
  assert.equal(saveAvatar(avatarKey(user('', 1)), 'x'), false);
  assert.deepEqual(keys.map(readAvatar), ['0', '1', '2']);
  saveAvatar(keys[1], '');
  assert.deepEqual(keys.map(readAvatar), ['0', '', '2']);
  assert.equal(avatarKey(null), '');
  assert.equal(avatarKey({ ...user('a', 1), authenticated: false }), '');
});
