from redis.asyncio import Redis

from app.core.config import get_settings


async def create_redis() -> Redis:
    return Redis.from_url(get_settings().effective_redis_url, decode_responses=True)
