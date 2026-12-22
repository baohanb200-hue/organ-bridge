import json
import os
import time
from typing import List, Optional

from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import StreamingResponse
from google import genai
from google.genai import types
from pydantic import BaseModel

app = FastAPI(title="organ-bridge")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)

SYSTEM_PROMPT = (
    "Bạn là organ, trợ lý AI tiếng Việt chạy trong ứng dụng organ. "
    "Trả lời rõ ràng, ngắn gọn, tự nhiên và hữu ích."
)

GEMINI_MODEL_DEFAULT = os.environ.get("GEMINI_MODEL", "gemini-3.5-flash-lite")


class ChatMessage(BaseModel):
    role: str
    content: str


class ChatRequest(BaseModel):
    model: Optional[str] = None
    messages: List[ChatMessage]
    max_tokens: Optional[int] = 1024
    temperature: Optional[float] = 0.7
    stream: Optional[bool] = False


def get_gemini_client() -> genai.Client:
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        raise HTTPException(
            status_code=500,
            detail="Chưa cấu hình GEMINI_API_KEY trong Render Environment.",
        )
    return genai.Client(api_key=api_key)


def build_prompt_and_config(req: ChatRequest):
    system_parts = [SYSTEM_PROMPT]
    lines = []
    for m in req.messages:
        if m.role == "system":
            system_parts.append(m.content)
        elif m.role == "assistant":
            lines.append(f"Assistant: {m.content}")
        else:
            lines.append(f"User: {m.content}")

    prompt = "\n".join(lines) if lines else "Xin chào"
    config = types.GenerateContentConfig(
        system_instruction="\n\n".join(system_parts),
        max_output_tokens=req.max_tokens or 1024,
        temperature=req.temperature if req.temperature is not None else 0.7,
        thinking_config=types.ThinkingConfig(thinking_budget=0),
    )
    target_model = (
        req.model if (req.model and req.model.startswith("gemini-")) else GEMINI_MODEL_DEFAULT
    )
    return prompt, config, target_model


@app.get("/")
def root():
    return {
        "status": "ok",
        "service": "organ-bridge",
        "streaming": True,
        "model": GEMINI_MODEL_DEFAULT,
        "gemini_ready": bool(os.environ.get("GEMINI_API_KEY", "").strip()),
    }


@app.get("/ping")
def ping():
    return {"pong": True, "ts": int(time.time())}


@app.post("/v1/chat/completions")
def chat_completions(req: ChatRequest):
    client = get_gemini_client()
    prompt, config, target_model = build_prompt_and_config(req)
    req_id = f"chatcmpl-{int(time.time() * 1000)}"
    created = int(time.time())

    if req.stream:
        def event_stream():
            # Chunk mở đầu với role=assistant
            first_chunk = {
                "id": req_id,
                "object": "chat.completion.chunk",
                "created": created,
                "model": target_model,
                "choices": [{"index": 0, "delta": {"role": "assistant"}, "finish_reason": None}],
            }
            yield f"data: {json.dumps(first_chunk, ensure_ascii=False)}\n\n"

            try:
                for chunk in client.models.generate_content_stream(
                    model=target_model,
                    contents=prompt,
                    config=config,
                ):
                    text = getattr(chunk, "text", None)
                    if text:
                        payload = {
                            "id": req_id,
                            "object": "chat.completion.chunk",
                            "created": created,
                            "model": target_model,
                            "choices": [{"index": 0, "delta": {"content": text}, "finish_reason": None}],
                        }
                        yield f"data: {json.dumps(payload, ensure_ascii=False)}\n\n"

                done_chunk = {
                    "id": req_id,
                    "object": "chat.completion.chunk",
                    "created": created,
                    "model": target_model,
                    "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                }
                yield f"data: {json.dumps(done_chunk, ensure_ascii=False)}\n\n"
            except Exception as e:
                err_chunk = {
                    "id": req_id,
                    "object": "chat.completion.chunk",
                    "created": created,
                    "model": target_model,
                    "choices": [
                        {
                            "index": 0,
                            "delta": {"content": f"\n[Lỗi stream Gemini: {e}]"},
                            "finish_reason": "stop",
                        }
                    ],
                }
                yield f"data: {json.dumps(err_chunk, ensure_ascii=False)}\n\n"

            yield "data: [DONE]\n\n"

        return StreamingResponse(
            event_stream(),
            media_type="text/event-stream",
            headers={
                "Cache-Control": "no-cache",
                "Connection": "keep-alive",
                "X-Accel-Buffering": "no",
            },
        )

    # Chế độ không streaming
    try:
        resp = client.models.generate_content(
            model=target_model,
            contents=prompt,
            config=config,
        )
        reply = resp.text or ""
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Lỗi gọi Gemini: {e}")

    return {
        "id": req_id,
        "object": "chat.completion",
        "created": created,
        "model": target_model,
        "choices": [
            {
                "index": 0,
                "message": {"role": "assistant", "content": reply},
                "finish_reason": "stop",
            }
        ],
    }
