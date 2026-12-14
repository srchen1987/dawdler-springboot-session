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
package com.anywide.dawdler.clientplug.web.session.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.anywide.dawdler.clientplug.web.session.http.DawdlerHttpSession;
import com.anywide.dawdler.clientplug.web.session.message.RedisMessageOperator;
import com.anywide.dawdler.core.serializer.Serializer;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.util.Pool;

/**
 * @author jackson.song
 * @version V1.0
 * @Title RedisSessionStore.java
 * @Description session存储 基于redis的实现
 * @date 2016年6月16日
 * @email suxuan696@gmail.com
 */
public class RedisSessionStore implements SessionStore {
	public final static String SESSIONKEY_PREFIX = "session:";
	private static final Logger logger = LoggerFactory.getLogger(RedisSessionStore.class);
	private final Pool<Jedis> jedisPool;
	private final Serializer serializer;
	GetAttributesJedisExecutor getAttributesJedisExecutor = new GetAttributesJedisExecutor();
	GetAttributeJedisExecutor getAttributeJedisExecutor = new GetAttributeJedisExecutor();
	SaveSessionJedisExecutor saveSessionJedisExecutor = new SaveSessionJedisExecutor();
	RemoveSessionJedisExecutor removeSessionJedisExecutor = new RemoveSessionJedisExecutor();

	public RedisSessionStore(Pool<Jedis> jedisPool, Serializer serializer) {
		this.jedisPool = jedisPool;
		this.serializer = serializer;
	}

	private <T> T execute(Pool<Jedis> jedisPool, JedisExecutor<T> executor, Object attr) throws Exception {
		Jedis jedis = null;
		try {
			jedis = jedisPool.getResource();
			return executor.execute(jedis, attr);
		} finally {
			if (jedis != null) {
				jedis.close();
			}
		}
	}

	/**
	 * 将session原子地保存到redis中,不存在时创建,已持久化的session要求redis中key必须仍存在
	 * @param session
	 * @return void
	 * @throws Exception
	 * @Title saveSession
	 */
	@Override
	public void saveSession(DawdlerHttpSession session) throws Exception {
		execute(jedisPool, saveSessionJedisExecutor, session);
	}

	/**
	 * 通过Lua脚本原子保存session:先校验key存在性(已持久化过的session不允许复活已过期/被删除的key),
	 * 再写入新增属性、删除移除属性、发布变更通知、续期TTL,全程原子,消除了pipeline先hmset后expire之间
	 * key被并发删除导致的部分写入问题
	 * <p>
	 * KEYS[1] = session key<br>
	 * ARGV[1] = ttl秒数(<=0表示跳过EXPIRE,session永不过期)<br>
	 * ARGV[2] = 发布频道<br>
	 * ARGV[3] = 发布内容<br>
	 * ARGV[4] = "1"表示key不存在时创建(首次保存), "0"表示key必须已存在<br>
	 * ARGV[5] = hset字段数量N(前2对固定为creationTime/lastAccessedTime), 随后跟N组field/value<br>
	 * 再跟1个hdel字段数量M, 随后跟M个field; 仅当存在真实属性变更时才发布RELOAD通知
	 */
	private static final String SAVE_SESSION_SCRIPT = """
			local key = KEYS[1]
			local ttl = tonumber(ARGV[1])
			local channel = ARGV[2]
			local message = ARGV[3]
			local setCount = tonumber(ARGV[5])
			local idx = 6
			if ARGV[4] == '0' and redis.call('EXISTS', key) == 0 then
			  return 0
			end
			for i = 1, setCount do
			  redis.call('HSET', key, ARGV[idx], ARGV[idx + 1])
			  idx = idx + 2
			end
			local delCount = tonumber(ARGV[idx])
			idx = idx + 1
			for i = 1, delCount do
			  redis.call('HDEL', key, ARGV[idx])
			  idx = idx + 1
			end
			if setCount > 2 or delCount > 0 then
			  redis.call('PUBLISH', channel, message)
			end
			if ttl > 0 then
			  redis.call('EXPIRE', key, ttl)
			end
			return 1
			""";

	public class SaveSessionJedisExecutor implements JedisExecutor<Long> {
		private final byte[] scriptBytes = SAVE_SESSION_SCRIPT.getBytes(StandardCharsets.UTF_8);

		@Override
		public Long execute(Jedis jedis, Object attr) throws Exception {
			DawdlerHttpSession session = (DawdlerHttpSession) attr;
			String id = SESSIONKEY_PREFIX + session.getId();
			session.setLastAccessedTime(System.currentTimeMillis());// 每次保存都同步访问时间,避免跨节点读取到陈旧时间
			List<byte[]> args = new ArrayList<>();
			int ttl = session.getMaxInactiveInterval();
			ttl = ttl <= 0 ? -1 : Math.max(1, ttl - 5);// <=0按Servlet语义永不过期,负数通知Lua跳过EXPIRE
			args.add(String.valueOf(ttl).getBytes(StandardCharsets.UTF_8));
			args.add(RedisMessageOperator.CHANNEL_ATTRIBUTE_CHANGE_RELOAD.getBytes(StandardCharsets.UTF_8));
			args.add((id + "$" + session.getSessionSign()).getBytes(StandardCharsets.UTF_8));
			args.add((session.isPersisted() ? "0" : "1").getBytes(StandardCharsets.UTF_8));
			Map<String, Object> attributesAddNew = session.getAttributesAddNew();
			List<byte[]> pairs = new ArrayList<>();
			pairs.add(DawdlerHttpSession.CREATION_TIME_KEY.getBytes(StandardCharsets.UTF_8));
			pairs.add(serializer.serialize(session.getCreationTime()));
			pairs.add(DawdlerHttpSession.LAST_ACCESSED_TIME_KEY.getBytes(StandardCharsets.UTF_8));
			pairs.add(serializer.serialize(session.getLastAccessedTime()));
			for (Entry<String, Object> entry : attributesAddNew.entrySet()) {
				if (DawdlerHttpSession.CREATION_TIME_KEY.equals(entry.getKey())
						|| DawdlerHttpSession.LAST_ACCESSED_TIME_KEY.equals(entry.getKey())) {
					continue;// 时间字段已在上方固定写入
				}
				try {
					byte[] key = entry.getKey().getBytes(StandardCharsets.UTF_8);
					byte[] value = serializer.serialize(entry.getValue());
					pairs.add(key);// 先序列化成功再成对加入,避免失败时count与ARGV错位
					pairs.add(value);
				} catch (Exception e) {
					logger.error("serialize attribute failed, sessionKey: {}, attribute: {}", session.getId(),
							entry.getKey(), e);
				}
			}
			args.add(String.valueOf(pairs.size() / 2).getBytes(StandardCharsets.UTF_8));
			args.addAll(pairs);
			List<String> removeKeys = session.getAttributesRemoveNewKeys();
			args.add(String.valueOf(removeKeys.size()).getBytes(StandardCharsets.UTF_8));
			for (String removeKey : removeKeys) {
				args.add(removeKey.getBytes(StandardCharsets.UTF_8));
			}
			Object result = jedis.eval(scriptBytes, List.of(id.getBytes(StandardCharsets.UTF_8)), args);
			Long saved = (Long) result;
			if (saved != null && saved == 1) {
				session.setPersisted(true);
			} else {
				logger.warn("session expired or deleted in redis, invalidate locally, sessionKey: {}", session.getId());
				session.invalidate();
			}
			return saved;
		}
	}

	@Override
	public Map<byte[], byte[]> getAttributes(String sessionKey) throws Exception {
		return execute(jedisPool, getAttributesJedisExecutor, SESSIONKEY_PREFIX + sessionKey);
	}

	@Override
	public byte[] getAttribute(String sessionKey, String attribute) throws Exception {
		return execute(jedisPool, getAttributeJedisExecutor,
				new byte[][] { (SESSIONKEY_PREFIX + sessionKey).getBytes(), attribute.getBytes() });
	}

	@Override
	public void removeSession(String sessionKey) throws Exception {
		execute(jedisPool, removeSessionJedisExecutor, sessionKey);
	}

	public Pool<Jedis> getJedisPool() {
		return jedisPool;
	}

	public interface JedisExecutor<T> {
		T execute(Jedis jedis, Object attr) throws Exception;
	}

	public class GetAttributesJedisExecutor implements JedisExecutor<Map<byte[], byte[]>> {
		@Override
		public Map<byte[], byte[]> execute(Jedis jedis, Object attr) throws Exception {
			return jedis.hgetAll(attr.toString().getBytes());
		}
	}

	public class GetAttributeJedisExecutor implements JedisExecutor<byte[]> {
		@Override
		public byte[] execute(Jedis jedis, Object attr) throws Exception {
			byte[][] datas = (byte[][]) attr;
			return jedis.hget(datas[0], datas[1]);
		}
	}

	public class RemoveSessionJedisExecutor implements JedisExecutor<Void> {
		@Override
		public Void execute(Jedis jedis, Object attr) throws Exception {
			jedis.del(SESSIONKEY_PREFIX + attr);
			return null;
		}
	}

}
