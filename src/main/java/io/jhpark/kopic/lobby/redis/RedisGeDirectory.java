package io.jhpark.kopic.lobby.redis;

import java.util.Optional;
import java.util.Set;

import io.jhpark.kopic.lobby.config.LobbyProperties;
import io.jhpark.kopic.lobby.config.RedisKeyProperties;
import io.jhpark.kopic.lobby.support.LobbyException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class RedisGeDirectory implements GeDirectory {

	private static final String ACTIVE = "ACTIVE";
	private static final String DRAIN = "DRAIN";

	private final StringRedisTemplate redisTemplate;
	private final RedisKeyProperties redisKeyProperties;
	private final LobbyProperties lobbyProperties;
	private final RedisGeIndexCleaner geIndexCleaner;

	@Override
	public Optional<String> findQuickRouteGeId() {
		try {
			Optional<String> quickCandidateGeId = findQuickCandidateGeId();
			if (quickCandidateGeId.isPresent()) {
				log.info("ge directory selected type=quick source=quickAvailable geId={}", quickCandidateGeId.get());
				return quickCandidateGeId;
			}

			Optional<String> loadCandidateGeId = findLowestLoadActiveGeId();
			if (loadCandidateGeId.isPresent()) {
				log.info("ge directory selected type=quick source=geLoad geId={}", loadCandidateGeId.get());
			} else {
				log.warn("ge directory candidate missing type=quick");
			}
			return loadCandidateGeId;
		} catch (DataAccessException exception) {
			log.warn("ge directory lookup failed type=quick", exception);
			throw LobbyException.routeUnavailable("Redis directory lookup failed", exception);
		}
	}

	@Override
	public Optional<String> findPrivateCreateGeId() {
		try {
			Optional<String> geId = findLowestLoadActiveGeId();
			if (geId.isPresent()) {
				log.info("ge directory selected type=private-create source=geLoad geId={}", geId.get());
			} else {
				log.warn("ge directory candidate missing type=private-create");
			}
			return geId;
		} catch (DataAccessException exception) {
			log.warn("ge directory lookup failed type=private-create", exception);
			throw LobbyException.routeUnavailable("Redis directory lookup failed", exception);
		}
	}

	@Override
	public Optional<String> findGeIdByRoomCode(String roomCode) {
		try {
			String geId = redisTemplate.opsForValue().get(redisKeyProperties.roomCodeKey(roomCode));
			if (geId == null) {
				log.warn("ge directory roomCode missing roomCode={}", roomCode);
				return Optional.empty();
			}
			Optional<String> state = findGeState(geId);
			if (state.isEmpty()) {
				log.error("ge directory roomCode points to missing ge state roomCode={} geId={}", roomCode, geId);
				geIndexCleaner.removeRoutableIndexes(geId);
				geIndexCleaner.cleanupRoomCodeIfStillMapped(roomCode, geId);
				return Optional.empty();
			}
			if (!isKnownState(state.get())) {
				log.warn("ge directory roomCode points to unknown ge state roomCode={} geId={} state={}",
						roomCode, geId, state.get());
			}
			log.info("ge directory selected type=private-join source=roomCode roomCode={} geId={} state={}",
					roomCode, geId, state.get());
			return Optional.of(geId);
		} catch (DataAccessException exception) {
			log.warn("ge directory lookup failed type=private-join roomCode={}", roomCode, exception);
			throw LobbyException.routeUnavailable("Redis directory lookup failed", exception);
		}
	}

	private Optional<String> findQuickCandidateGeId() {
		int scanLimit = lobbyProperties.quickCandidateScanLimit();
		if (scanLimit <= 0) {
			log.debug("quick candidate scan skipped scanLimit={}", scanLimit);
			return Optional.empty();
		}

		log.debug("quick candidate scan started key={} scanLimit={}", redisKeyProperties.quickAvailable(), scanLimit);
		Set<String> members = redisTemplate.opsForZSet()
				.range(redisKeyProperties.quickAvailable(), 0, scanLimit - 1L);
		if (members == null) {
			log.debug("quick candidate scan empty key={}", redisKeyProperties.quickAvailable());
			return Optional.empty();
		}

		for (String member : members) {
			Optional<QuickCandidate> candidate = parseQuickCandidate(member);
			if (candidate.isEmpty()) {
				continue;
			}
			if (isActiveQuickCandidate(candidate.get())) {
				return Optional.of(candidate.get().geId());
			}
		}
		return Optional.empty();
	}

	private Optional<String> findLowestLoadActiveGeId() {
		Set<String> geIds = redisTemplate.opsForZSet().range(redisKeyProperties.geLoad(), 0, -1);
		if (geIds == null) {
			return Optional.empty();
		}

		for (String geId : geIds) {
			if (isActiveLoadCandidate(geId)) {
				return Optional.of(geId);
			}
		}
		return Optional.empty();
	}

	private Optional<QuickCandidate> parseQuickCandidate(String member) {
		int separatorIndex = member.indexOf(':');
		if (separatorIndex <= 0) {
			return Optional.empty();
		}
		return Optional.of(new QuickCandidate(member, member.substring(0, separatorIndex)));
	}

	private boolean isActiveQuickCandidate(QuickCandidate candidate) {
		Optional<String> state = findGeState(candidate.geId());
		if (state.isPresent() && isActiveState(state.get())) {
			return true;
		}

		if (state.isEmpty()) {
			log.error("quick candidate points to missing ge state geId={} member={}",
					candidate.geId(), candidate.member());
			geIndexCleaner.removeRoutableIndexes(candidate.geId(), candidate.member());
			return false;
		}

		log.warn("quick candidate skipped non-active ge state geId={} state={} member={}",
				candidate.geId(), state.get(), candidate.member());
		geIndexCleaner.removeRoutableIndexes(candidate.geId(), candidate.member());
		return false;
	}

	private boolean isActiveLoadCandidate(String geId) {
		Optional<String> state = findGeState(geId);
		if (state.isPresent() && isActiveState(state.get())) {
			return true;
		}

		if (state.isEmpty()) {
			log.error("ge load member points to missing ge state geId={}", geId);
			geIndexCleaner.removeRoutableIndexes(geId);
			return false;
		}

		log.warn("ge load member skipped non-active ge state geId={} state={}", geId, state.get());
		geIndexCleaner.removeRoutableIndexes(geId);
		return false;
	}

	private Optional<String> findGeState(String geId) {
		return Optional.ofNullable(redisTemplate.opsForValue().get(redisKeyProperties.geKey(geId)));
	}

	private boolean isActiveState(String state) {
		return ACTIVE.equals(state);
	}

	private boolean isKnownState(String state) {
		return ACTIVE.equals(state) || DRAIN.equals(state);
	}

	private record QuickCandidate(String member, String geId) {
	}
}
