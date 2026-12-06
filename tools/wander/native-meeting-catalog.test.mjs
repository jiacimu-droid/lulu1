import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {meetupNames} from './meetup.mjs';

test('Android offers exactly the locations that have 3D meetup IDs, not legacy destinations', async () => {
 const src = await readFile(new URL('../../app/src/main/java/com/jiacimu/lulu/games/WanderMeetingSites.kt', import.meta.url), 'utf8');
 const names = src.match(/private val names = mapOf\(([\s\S]+?)\n    \)/)?.[1];
 assert.ok(names);
 assert.deepEqual(Object.fromEntries(Array.from(names.matchAll(/"(\w+)" to "([^"]+)"/g), m => [m[1], m[2]])), meetupNames);
 assert.match(src, /fun invitationOptions\(\): List<String> = names.values.toList\(\)/);
 assert.doesNotMatch(names, /世界入口|我的家|云眠原|浮光咖啡角/);
});
