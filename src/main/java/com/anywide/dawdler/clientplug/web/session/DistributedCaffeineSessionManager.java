/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.anywide.dawdler.clientplug.web.session;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.anywide.dawdler.clientplug.web.session.http.DawdlerHttpSession;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * @author jackson.song
 * @version V1.0
 * @Title DistributedCaffeineSessionManager.java
 * @Description caffeine session管理器的一个实现
 * @date 2016年6月16日
 * @email suxuan696@gmail.com
 */
public class DistributedCaffeineSessionManager extends AbstractDistributedSessionManager {
	private final int maxInactiveInterval;
	Cache<String, DawdlerHttpSession> sessions;

	public DistributedCaffeineSessionManager(int maxInactiveInterval, int maxSize) {
		this.maxInactiveInterval = maxInactiveInterval;
		sessions = Caffeine.newBuilder().maximumSize(maxSize).expireAfterAccess(maxInactiveInterval, TimeUnit.SECONDS)
				.build();
	}

	public DawdlerHttpSession getSession(String sessionKey) {
		return sessions.getIfPresent(sessionKey);
	}

	@Override
	public DawdlerHttpSession getOrLoadSession(String sessionKey, Function<String, DawdlerHttpSession> loader) {
		return sessions.get(sessionKey, loader::apply);
	}

	public int getMaxInactiveInterval() {
		return maxInactiveInterval;
	}

	@Override
	public void close() {
		invalidateAll();
	}

	@Override
	public void removeSession(String sessionKey) {
		DawdlerHttpSession session = sessions.asMap().remove(sessionKey);
		if (session != null) {
			session.clear();
		}
	}

	@Override
	public void addSession(String sessionKey, DawdlerHttpSession dawdlerHttpSession) {
		sessions.put(sessionKey, dawdlerHttpSession);
	}

	@Override
	public void removeSession(DawdlerHttpSession dawdlerHttpSession) {
		if (dawdlerHttpSession != null) {
			dawdlerHttpSession.clear();
			sessions.invalidate(dawdlerHttpSession.getId());
		}
	}

	@Override
	public void invalidateAll() {
		sessions.invalidateAll();
	}
}
