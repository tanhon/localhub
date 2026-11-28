from app.learning_routes import router
from app.main import create_app

# 兼容原来的 main:app 调试入口，保留 FastAPI 学习示例。
app = create_app()
app.include_router(router)
