import os
from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from google import genai
from google.genai import types

API_KEY = os.environ.get("GOOGLE_API_KEY", "")
client = genai.Client(api_key=API_KEY) if API_KEY else None
FAST_MODELS = ["gemini-3.5-flash-lite", "gemini-3.8-flash"]

ORGAN_SYS = (
    "Bạn là organ, trợ lý AI thông minh, ngắn gọn, chính xác. "
    "Luôn xưng là organ. Không bao giờ tự nhận là LFM, Liquid AI hay mô hình khác."
)

def build_config(sys_prompt: str, max_tokens: int = 2048):
    kwargs = dict(system_instruction=sys_prompt, temperature=0.5, max_output_tokens=max_tokens)
    try:
        kwargs["thinking_config"] = types.ThinkingConfig(thinking_budget=0)
    except Exception:
        pass
    return types.GenerateContentConfig(**kwargs)

app = FastAPI()
app.add_middleware(CORSMiddleware, allow_origins=["*"], allow_methods=["*"], allow_headers=["*"])

@app.get("/")
@app.get("/ping")
async def ping():
    return {"ok": True, "name": "organ"}

@app.post("/v1/chat/completions")
async def chat_completions(req: Request):
    if not client:
        return {"choices": [{"index": 0, "message": {"role": "assistant", "content": "Thiếu GOOGLE_API_KEY trong Environment Variables."}, "finish_reason": "stop"}]}

    body = await req.json()
    messages = body.get("messages", [])
    sys_parts = [ORGAN_SYS]
    contents = []
    for m in messages:
        role = m.get("role", "user")
        content = m.get("content", "")
        if isinstance(content, list):
            content = " ".join(x.get("text", "") for x in content if isinstance(x, dict))
        if role == "system" and content:
            sys_parts.append(str(content))
        else:
            g_role = "model" if role == "assistant" else "user"
            contents.append(types.Content(role=g_role, parts=[types.Part(text=str(content))]))
    if not contents:
        contents = [types.Content(role="user", parts=[types.Part(text="Xin chào")])]

    cfg = build_config("\n".join(sys_parts), max_tokens=int(body.get("max_tokens") or 2048))
    reply_text, last_err = "", ""
    for model_name in FAST_MODELS:
        try:
            resp = client.models.generate_content(model=model_name, contents=contents, config=cfg)
            reply_text = resp.text or ""
            break
        except Exception as e:
            last_err = str(e)
    if not reply_text and last_err:
        reply_text = f"Lỗi Gemini: {last_err}"

    return {
        "id": "organ-render-1",
        "object": "chat.completion",
        "model": FAST_MODELS[0],
        "choices": [{"index": 0, "message": {"role": "assistant", "content": reply_text}, "finish_reason": "stop"}],
    }
