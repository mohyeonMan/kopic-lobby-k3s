package io.jhpark.kopic.lobby.redis;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.jhpark.kopic.lobby.config.RedisKeyProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
class RedisGeIndexCleaner {

	private static final RedisScript<Long> DELETE_IF_VALUE_MATCHES = RedisScript.of(
			"if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
			Long.class
	);

	private final StringRedisTemplate redisTemplate;
	private final RedisKeyProperties redisKeyProperties;

	void cleanupMissingGe(String geId) {
		cleanupRoutableIndexes(geId, Set.of());
	}

	void cleanupMissingGe(String geId, String knownQuickMember) {
		cleanupRoutableIndexes(geId, Set.of(knownQuickMember));
	}

	void cleanupNonActiveGe(String geId) {
		cleanupRoutableIndexes(geId, Set.of());
	}

	void cleanupNonActiveGe(String geId, String knownQuickMember) {
		cleanupRoutableIndexes(geId, Set.of(knownQuickMember));
	}

	void cleanupRoomCodeIfStillMapped(String roomCode, String geId) {
		try {
			String roomCodeKey = redisKeyProperties.roomCodeKey(roomCode);
			Long removed = redisTemplate.execute(DELETE_IF_VALUE_MATCHES, List.of(roomCodeKey), geId);
			if (removed != null && removed > 0) {
				log.warn("stale roomCode mapping removed roomCode={} geId={}", roomCode, geId);
			}
		} catch (DataAccessException exception) {
			log.warn("stale roomCode mapping cleanup failed roomCode={} geId={}", roomCode, geId, exception);
		}
	}

	private void cleanupRoutableIndexes(String geId, Set<String> knownQuickMembers) {
		removeGeLoadMember(geId);
		cleanupQuickIndexes(geId, knownQuickMembers);
	}

	private void removeGeLoadMember(String geId) {
		try {
			Long removed = redisTemplate.opsForZSet().remove(redisKeyProperties.geLoad(), geId);
			if (removed != null && removed > 0) {
				log.warn("stale ge load member removed geId={} removed={}", geId, removed);
			}
		} catch (DataAccessException exception) {
			log.warn("stale ge load member cleanup failed geId={}", geId, exception);
		}
	}

	private void cleanupQuickIndexes(String geId, Set<String> knownQuickMembers) {
		try {
			Set<String> quickMembers = quickMembersFor(geId, knownQuickMembers);
			if (!quickMembers.isEmpty()) {
				Long removed = redisTemplate.opsForZSet()
						.remove(redisKeyProperties.quickAvailable(), quickMembers.toArray());
				if (removed != null && removed > 0) {
					log.warn("stale quick members removed geId={} removed={}", geId, removed);
				}
			}

			String quickGeRoomsKey = redisKeyProperties.quickGeRoomsKey(geId);
			Boolean deleted = redisTemplate.delete(quickGeRoomsKey);
			if (Boolean.TRUE.equals(deleted)) {
				log.warn("stale quick ge rooms index removed geId={} key={}", geId, quickGeRoomsKey);
			}
		} catch (DataAccessException exception) {
			log.warn("stale quick index cleanup failed geId={}", geId, exception);
		}
	}

	private Set<String> quickMembersFor(String geId, Set<String> knownQuickMembers) {
		Set<String> quickMembers = new HashSet<>(knownQuickMembers);
		String quickGeRoomsKey = redisKeyProperties.quickGeRoomsKey(geId);
		Set<String> roomIds = redisTemplate.opsForSet().members(quickGeRoomsKey);
		if (roomIds != null) {
			for (String roomId : roomIds) {
				quickMembers.add(geId + ":" + roomId);
			}
		}

		if (!quickMembers.isEmpty()) {
			return quickMembers;
		}

		Set<String> allQuickMembers = redisTemplate.opsForZSet().range(redisKeyProperties.quickAvailable(), 0, -1);
		if (allQuickMembers == null) {
			return quickMembers;
		}

		String geMemberPrefix = geId + ":";
		for (String member : allQuickMembers) {
			if (member.startsWith(geMemberPrefix)) {
				quickMembers.add(member);
			}
		}
		return quickMembers;
	}
}
