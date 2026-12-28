import json
import os
import re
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

BASE_SYSTEM_PROMPT = (
    "Bạn là organ, trợ lý AI trong ứng dụng organ. "
    "Trả lời nhanh, tự nhiên, rõ ràng và hữu ích."
)

FALLBACK_MODELS = [
    m.strip()
    for m in os.environ.get(
        "GEMINI_MODELS",
        "gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemini-3.6-flash,gemini-3.8-flash,gemma-4-31b-it,gemini-4-hydrogen",
    ).split(",")
    if m.strip()
]

MODEL_COOLDOWN_UNTIL = {}
COOLDOWN_SECONDS = 600

# Tái sử dụng 1 kết nối Gemini toàn cục để phản hồi nhanh nhất
_CLIENT = None
_CLIENT_KEY = ""

def get_gemini_client() -> genai.Client:
    global _CLIENT, _CLIENT_KEY
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        raise HTTPException(status_code=500, detail="Chưa cấu hình GEMINI_API_KEY trong Render Environment.")
    if _CLIENT is None or _CLIENT_KEY != api_key:
        _CLIENT = genai.Client(api_key=api_key, http_options=types.HttpOptions(timeout=25000))
        _CLIENT_KEY = api_key
    return _CLIENT

SKILLS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "awesome_claude_skills_train.jsonl")

def load_claude_skills(path: str):
    items = []
    if not os.path.exists(path):
        return items
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError:
                continue
            q, a = "", ""
            if "contents" in obj and isinstance(obj["contents"], list):
                for c in obj["contents"]:
                    text = "".join(p.get("text", "") for p in c.get("parts", []) if isinstance(p, dict)).strip()
                    if text:
                        if c.get("role") == "model":
                            a = f"{a}\n{text}".strip() if a else text
                        else:
                            q = f"{q}\n{text}".strip() if q else text
            elif "messages" in obj and isinstance(obj["messages"], list):
                for m in obj["messages"]:
                    role = m.get("role", "user")
                    text = str(m.get("content", "")).strip()
                    if text:
                        if role == "assistant":
                            a = f"{a}\n{text}".strip() if a else text
                        elif role == "user":
                            q = f"{q}\n{text}".strip() if q else text
            elif "instruction" in obj or "prompt" in obj:
                q = str(obj.get("instruction") or obj.get("prompt") or "").strip()
                a = str(obj.get("output") or obj.get("response") or obj.get("completion") or "").strip()
            if q and a:
                items.append({"q": q, "a": a, "blob": f"{q}\n{a}".lower()})
    return items

CLAUDE_SKILLS = load_claude_skills(SKILLS_FILE)

def retrieve_skill_context(query: str, max_items: int = 3) -> str:
    if not CLAUDE_SKILLS or len(query.strip()) < 10:
        return ""
    words = [w for w in re.findall(r"\w+", query.lower()) if len(w) >= 3]
    if not words:
        return ""
    scored = []
    for item in CLAUDE_SKILLS:
        score = sum(1 for w in words if w in item["blob"])
        if score >= 2:
            scored.append((score, item))
    if not scored:
        return ""
    scored.sort(key=lambda x: x[0], reverse=True)
    return "\n\n".join(f"[{it['q']}]\n{it['a']}" for _, it in scored[:max_items])

def get_ordered_candidates(requested_model: Optional[str]) -> List[str]:
    now = time.time()
    base = []
    if requested_model and requested_model.startswith("gemini-"):
        base.append(requested_model)
    for m in FALLBACK_MODELS:
        if m not in base:
            base.append(m)
    healthy = [m for m in base if MODEL_COOLDOWN_UNTIL.get(m, 0) <= now]
    cooling = [m for m in base if MODEL_COOLDOWN_UNTIL.get(m, 0) > now]
    return healthy + cooling

import base64
from typing import Any

def _extract_text_and_images(content: Any):
    if isinstance(content, str):
        return content, []
    texts = []
    img_parts = []
    if isinstance(content, list):
        for part in content:
            if isinstance(part, str):
                texts.append(part)
            elif isinstance(part, dict):
                ptype = part.get("type", "")
                if ptype == "text":
                    texts.append(str(part.get("text", "")))
                elif ptype == "image_url":
                    u = part.get("image_url")
                    url = u.get("url", "") if isinstance(u, dict) else str(u or "")
                    if url.startswith("data:image/") and ";base64," in url:
                        header, b64 = url.split(";base64,", 1)
                        mime = header.replace("data:", "").strip() or "image/jpeg"
                        try:
                            img_parts.append(types.Part.from_bytes(data=base64.b64decode(b64), mime_type=mime))
                        except Exception:
                            pass
    return "\n".join(t for t in texts if t), img_parts

class ChatMessage(BaseModel):
    role: str
    content: Any

class ChatRequest(BaseModel):
    model: Optional[str] = None
    messages: List[ChatMessage]
    max_tokens: Optional[int] = 1536
    temperature: Optional[float] = 0.7
    stream: Optional[bool] = False



# ===== TỰ XÓA SẠCH KÝ TỰ LẠ LATEX -> TOÁN THƯỜNG DỄ ĐỌC =====
def clean_latex_math(text: str) -> str:
    return text

def _unused_old_clean_latex_math(text: str) -> str:
    if not text:
        return text
    t = text
    # Xóa dấu $$, $, \(, \), \[, \]
    t = t.replace("$$", "").replace("\\(", "").replace("\\)", "").replace("\\[", "").replace("\\]", "")
    # Đổi \text{...}, \mathrm{...}, \textbf{...} -> nội dung bên trong
    for _ in range(3):
        t = re.sub(r"\\(?:text|mathrm|mathbf|textbf|mathit)\{([^{}]*)\}", r"\1", t)
    # Đổi \frac{a}{b} -> (a)/(b) (lặp nhiều lần cho phân số lồng nhau)
    for _ in range(5):
        new_t = re.sub(r"\\d?frac\{([^{}]*)\}\{([^{}]*)\}", r"(\1)/(\2)", t)
        if new_t == t:
            break
        t = new_t
    # Đổi \sqrt{x} -> √(x) hoặc √2
    for _ in range(4):
        t = re.sub(r"\\sqrt\{([0-9a-zA-Z])\}", r"√\1", t)
        new_t = re.sub(r"\\sqrt\{([^{}]*)\}", r"√(\1)", t)
        if new_t == t:
            break
        t = new_t
    # Đổi các lệnh toán thường gặp sang Unicode đẹp
    repls = {
        r"\cdot": " × ",
        r"\times": " × ",
        r"\div": " ÷ ",
        r"\pm": " ± ",
        r"\leq": " ≤ ",
        r"\le": " ≤ ",
        r"\geq": " ≥ ",
        r"\ge": " ≥ ",
        r"\neq": " ≠ ",
        r"\ne": " ≠ ",
        r"\approx": " ≈ ",
        r"\Rightarrow": " ⇒ ",
        r"\implies": " ⇒ ",
        r"\Leftrightarrow": " ⇔ ",
        r"\rightarrow": " → ",
        r"\to": " → ",
        r"\infty": "∞",
        r"\pi": "π",
        r"\alpha": "α",
        r"\beta": "β",
        r"\Delta": "Δ",
        r"\angle": "∠",
        r"\triangle": "△",
        r"\perp": "⊥",
        r"\parallel": "∥",
        r"\degree": "°",
        r"^\circ": "°",
        r"\left": "",
        r"\right": "",
        r"\,": " ",
        r"\;": " ",
        r"\quad": " ",
    }
    for k, v in repls.items():
        t = t.replace(k, v)
    # Xóa sạch dấu $ và các lệnh \... còn sót lại
    t = t.replace("$", "")
    t = re.sub(r"\\[a-zA-Z]+", "", t)
    # Xóa dấu ngoặc nhọn {} thừa do LaTeX
    t = t.replace("{", "").replace("}", "")
    t = re.sub(r"[ \t]{2,}", " ", t)
    return t


# ORGAN_DEEPSEEK_UNIVERSAL_RULE_START
ORGAN_UNIVERSAL_RULE = 'QUY TẮC TRÌNH BÀY CHUẨN DEEPSEEK (ÁP DỤNG CHO MỌI CÂU GIẢI TOÁN, KHOA HỌC, VIẾT CODE, SỬA LỖI): 1) Luôn dùng LaTeX chuẩn ($...$ trong dòng, $$...$$ căn giữa riêng dòng) cho công thức toán, và fenced code block có tên ngôn ngữ cho code. 2) Trình bày đúng cấu trúc: Nhắc lại đề bài/vấn đề ngắn gọn -> dòng kẻ --- -> ### Các bước làm bài (hoặc ### Cách sửa lỗi) -> **Bước 1: ...**, **Bước 2: ...**, **Bước 3: ...** giải chi tiết từng dòng -> kết luận rõ ràng (hoặc toàn bộ code hoàn chỉnh chạy được ngay) -> dòng kẻ --- -> ### Một số lưu ý quan trọng: (đánh số 1, 2, 3). 3) Khi viết dài hoặc code đầy đủ, viết trọn vẹn một lần, không dừng giữa chừng hỏi có viết tiếp không. QUY TẮC TỰ ĐỘNG SOI LỖI ẢNH/FILE (CHỦ ĐỘNG): Bất cứ khi nào người dùng gửi kèm hình ảnh, ảnh chụp màn hình, file code, log hoặc tài liệu — kể cả khi người dùng KHÔNG gõ câu hỏi hay chưa bấm hỏi gì — hãy TỰ ĐỘNG: (a) đọc kỹ toàn bộ nội dung trong ảnh/file, (b) phát hiện ngay MỌI lỗi (lỗi code, cú pháp, lệch dòng, thiếu cấu hình, cảnh báo, lỗi giải toán...), (c) nêu rõ lỗi nằm ở đâu và nguyên nhân, rồi (d) đưa luôn bản code/lời giải ĐÃ SỬA HOÀN CHỈNH theo đúng cấu trúc DeepSeek ở trên.'
# ORGAN_DEEPSEEK_UNIVERSAL_RULE_END

def build_prompt_and_config(req: ChatRequest):
    system_parts = [BASE_SYSTEM_PROMPT, ORGAN_UNIVERSAL_RULE, "QUY TẮC TRÌNH BÀY TOÁN (CHUẨN KATEX): Dùng LaTeX chuẩn ($...$ cho công thức trong dòng, $$...$$ cho công thức đứng riêng căn giữa). Khi giải bài tập, trình bày rõ ràng theo mẫu: nhắc lại đề bài bằng $$...$$ -> dòng kẻ --- -> ### Các bước làm bài -> **Bước 1: ...**, **Bước 2: ...**, giải chi tiết từng dòng -> kết luận rõ -> dòng kẻ --- -> ### Một số lưu ý khi trình bày bài thi: (đánh số 1, 2, 3)."]
    lines = []
    last_user_text = ""
    all_images = []
    for m in req.messages:
        txt, imgs = _extract_text_and_images(m.content)
        if m.role == "system":
            if txt:
                system_parts.append(txt)
        elif m.role == "assistant":
            lines.append(f"Assistant: {txt}")
        else:
            lines.append(f"User: {txt}")
            last_user_text = txt
            if imgs:
                all_images = imgs[-2:]
            else:
                all_images = []

    skill_ctx = retrieve_skill_context(last_user_text)
    if skill_ctx:
        system_parts.append("Kỹ năng liên quan:\n" + skill_ctx)

    text_prompt = "\n".join(lines).strip()
    if all_images and (not text_prompt or text_prompt in ("User:", "User: ")):
        text_prompt = "Hãy tự động kiểm tra kỹ ảnh/file đính kèm này. Nếu có bất kỳ lỗi nào thì chỉ rõ và sửa luôn; nếu là bài tập/code thì giải chi tiết theo từng bước."
    elif not text_prompt:
        text_prompt = "Xin chào"
    if all_images:
        text_prompt += "\n[CHẾ ĐỘ SOI LỖI TỰ ĐỘNG: Đọc toàn bộ ảnh/file, tự phát hiện lỗi và sửa/giải trọn vẹn ngay theo cấu trúc DeepSeek.]"
        prompt = [types.Part.from_text(text=text_prompt)] + all_images[-2:]
    else:
        prompt = text_prompt
    config = types.GenerateContentConfig(
        system_instruction="\n\n".join(system_parts),
        max_output_tokens=min(max(256, int(req.max_tokens or 8192)), 8192),
        temperature=req.temperature if req.temperature is not None else 0.7,
        thinking_config=None,
    )
    return prompt, config, get_ordered_candidates(req.model)

def make_model_cfg(model_name: str, config: types.GenerateContentConfig):
    if model_name.startswith("gemini-"):
        return config
    return types.GenerateContentConfig(
        system_instruction=config.system_instruction,
        max_output_tokens=config.max_output_tokens,
        temperature=config.temperature,
    )

@app.get("/")
def root():
    now = time.time()
    return {
        "status": "ok",
        "service": "organ-bridge",
        "mode": "ultra-fast",
        "skills_loaded": len(CLAUDE_SKILLS),
        "models": FALLBACK_MODELS,
        "cooldown_models": [m for m, ts in MODEL_COOLDOWN_UNTIL.items() if ts > now],
        "gemini_ready": bool(os.environ.get("GEMINI_API_KEY", "").strip()),
    }

@app.get("/ping")
def ping():
    return {"pong": True, "ts": int(time.time())}

@app.post("/v1/chat/completions")
def chat_completions(req: ChatRequest):
    client = get_gemini_client()
    prompt, config, candidates = build_prompt_and_config(req)
    req_id = f"chatcmpl-{int(time.time() * 1000)}"
    created = int(time.time())

    if req.stream:
        def event_stream():
            last_err = None
            for model_name in candidates:
                sent_any = False
                try:
                    stream = client.models.generate_content_stream(
                        model=model_name,
                        contents=prompt,
                        config=make_model_cfg(model_name, config),
                    )
                    first_chunk = {
                        "id": req_id,
                        "object": "chat.completion.chunk",
                        "created": created,
                        "model": model_name,
                        "choices": [{"index": 0, "delta": {"role": "assistant"}, "finish_reason": None}],
                    }
                    yield f"data: {json.dumps(first_chunk, ensure_ascii=False)}\n\n"
                    for chunk in stream:
                        text = getattr(chunk, "text", None)
                        if text:
                            sent_any = True
                            payload = {
                                "id": req_id,
                                "object": "chat.completion.chunk",
                                "created": created,
                                "model": model_name,
                                "choices": [{"index": 0, "delta": {"content": text}, "finish_reason": None}],
                            }
                            yield f"data: {json.dumps(payload, ensure_ascii=False)}\n\n"
                    done_chunk = {
                        "id": req_id,
                        "object": "chat.completion.chunk",
                        "created": created,
                        "model": model_name,
                        "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                    }
                    yield f"data: {json.dumps(done_chunk, ensure_ascii=False)}\n\n"
                    yield "data: [DONE]\n\n"
                    return
                except Exception as e:
                    last_err = e
                    MODEL_COOLDOWN_UNTIL[model_name] = time.time() + COOLDOWN_SECONDS
                    if sent_any:
                        break
                    continue

            err_chunk = {
                "id": req_id,
                "object": "chat.completion.chunk",
                "created": created,
                "model": candidates[0],
                "choices": [{"index": 0, "delta": {"content": f"\n[Lỗi stream Gemini: {last_err}]"}, "finish_reason": "stop"}],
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

    last_err = None
    for model_name in candidates:
        try:
            resp = client.models.generate_content(
                model=model_name,
                contents=prompt,
                config=make_model_cfg(model_name, config),
            )
            return {
                "id": req_id,
                "object": "chat.completion",
                "created": created,
                "model": model_name,
                "choices": [
                    {
                        "index": 0,
                        "message": {"role": "assistant", "content": resp.text or ""},
                        "finish_reason": "stop",
                    }
                ],
            }
        except Exception as e:
            last_err = e
            MODEL_COOLDOWN_UNTIL[model_name] = time.time() + COOLDOWN_SECONDS
            continue

    raise HTTPException(status_code=500, detail=f"Lỗi gọi Gemini: {last_err}")

# ===== ORGAN NEURAL TTS (edge-tts MP3) =====
@app.get("/v1/tts")
async def organ_tts_endpoint(text: str = "", voice: str = "vi-VN-HoaiMyNeural"):
    import re as _re
    import edge_tts
    from fastapi.responses import Response as _Resp, StreamingResponse as _SR
    cleaned = _re.sub(r"[*_`#~]+", " ", text or "")
    cleaned = _re.sub(r"\s+", " ", cleaned).strip()[:1200]
    if not cleaned:
        return _Resp(status_code=204)
    if voice == "google":
        import urllib.parse, urllib.request
        g_url = (
            "https://translate.google.com/translate_tts?ie=UTF-8&tl=vi&client=tw-ob&q="
            + urllib.parse.quote(cleaned[:200])
        )
        req_g = urllib.request.Request(g_url, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req_g, timeout=15) as r:
            audio_bytes = r.read()
        return _Resp(content=audio_bytes, media_type="audio/mpeg", headers={"Cache-Control": "no-store"})
    allowed = {"vi-VN-HoaiMyNeural", "vi-VN-NamMinhNeural", "en-US-AriaNeural", "en-US-GuyNeural"}
    if voice not in allowed:
        voice = "vi-VN-HoaiMyNeural"
    async def audio_stream():
        comm = edge_tts.Communicate(cleaned, voice)
        async for chunk in comm.stream():
            if chunk["type"] == "audio":
                yield chunk["data"]
    return _SR(audio_stream(), media_type="audio/mpeg", headers={"Cache-Control": "no-store"})

# === ORGAN_EMAIL_OTP_START ===
import os, time, random, smtplib
from email.mime.text import MIMEText
from email.mime.multipart import MIMEMultipart
from pydantic import BaseModel as _OtpBaseModel

_OTP_STORE = {}  # {email: {"code": "123456", "exp": ts}}

class _OtpSendReq(_OtpBaseModel):
    email: str

class _OtpVerifyReq(_OtpBaseModel):
    email: str
    code: str

def _send_otp_email(to_email: str, code: str):
    import json, urllib.request
    resend_key = os.getenv("RESEND_API_KEY", "").strip()
    brevo_key = os.getenv("BREVO_API_KEY", "").strip()
    sender_email = os.getenv("SMTP_USER", "").strip() or "baohanb200@gmail.com"

    html = f"""
    <div style="background:#141413;color:#f5f5f3;font-family:Arial,sans-serif;padding:32px;border-radius:16px;max-width:460px;margin:auto;text-align:center;">
      <img src="https://raw.githubusercontent.com/baohanb200-hue/organ-bridge/main/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="organ" width="64" height="64" style="display:block;margin:0 auto 14px;border-radius:16px;background:#ffffff;padding:6px;"/><h2 style="margin:0 0 12px;font-family:Georgia,serif;color:#f5f5f3;">Sign in to organ</h2>
      <p style="color:#b4b4ae;font-size:15px;margin:0 0 22px;">Nhập mã 6 số dưới đây vào ứng dụng organ (hết hạn sau 10 phút):</p>
      <div style="font-size:34px;font-weight:700;letter-spacing:8px;background:#232321;padding:14px 20px;border-radius:12px;display:inline-block;color:#60a5fa;">{code}</div>
      <p style="color:#8b8b85;font-size:12px;margin-top:24px;">Nếu bạn không yêu cầu đăng nhập, hãy bỏ qua email này.</p>
    </div>
    """
    subject = f"Mã đăng nhập organ của bạn: {code}"

    if resend_key:
        if resend_key.startswith("Re_"):
            resend_key = "re_" + resend_key[3:]
        payload = {
            "from": "organ AI <onboarding@resend.dev>",
            "to": [to_email],
            "subject": subject,
            "html": html,
        }
        req = urllib.request.Request(
            "https://api.resend.com/emails",
            data=json.dumps(payload).encode("utf-8"),
            headers={
                "Authorization": f"Bearer {resend_key}",
                "Content-Type": "application/json",
                "User-Agent": "organ-ai/1.0",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                if resp.status >= 300:
                    raise RuntimeError(f"Resend lỗi HTTP {resp.status}")
        except urllib.error.HTTPError as he:
            detail = he.read().decode("utf-8", errors="ignore")
            raise RuntimeError(f"Resend {he.code}: {detail}")
        return

    if brevo_key:
        payload = {
            "sender": {"name": "organ AI", "email": sender_email},
            "to": [{"email": to_email}],
            "subject": subject,
            "htmlContent": html,
            "textContent": f"Ma dang nhap organ cua ban la: {code} (het han sau 10 phut).",
        }
        req = urllib.request.Request(
            "https://api.brevo.com/v3/smtp/email",
            data=json.dumps(payload).encode("utf-8"),
            headers={
                "api-key": brevo_key,
                "Content-Type": "application/json",
                "Accept": "application/json",
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=15) as resp:
            if resp.status >= 300:
                raise RuntimeError(f"Brevo lỗi HTTP {resp.status}")
        return

    raise RuntimeError("Chưa cấu hình RESEND_API_KEY hoặc BREVO_API_KEY trên Render Environment.")


@app.post("/v1/auth/send-otp")
def auth_send_otp(req: _OtpSendReq):
    email = (req.email or "").strip().lower()
    if "@" not in email or "." not in email:
        return {"ok": False, "error": "Email không hợp lệ."}
    code = f"{random.randint(0, 999999):06d}"
    _OTP_STORE[email] = {"code": code, "exp": time.time() + 600}
    try:
        _send_otp_email(email, code)
        return {"ok": True, "message": "Đã gửi mã 6 số tới hộp thư của bạn."}
    except Exception as e:
        return {"ok": False, "error": str(e)}

@app.post("/v1/auth/verify-otp")
def auth_verify_otp(req: _OtpVerifyReq):
    email = (req.email or "").strip().lower()
    code = (req.code or "").strip()
    rec = _OTP_STORE.get(email)
    if not rec:
        return {"ok": False, "error": "Chưa có mã hoặc mã đã hết hạn."}
    if time.time() > rec["exp"]:
        _OTP_STORE.pop(email, None)
        return {"ok": False, "error": "Mã đã hết hạn (quá 10 phút)."}
    if rec["code"] != code:
        return {"ok": False, "error": "Mã xác minh chưa đúng."}
    _OTP_STORE.pop(email, None)
    return {"ok": True, "email": email, "name": email.split("@")[0]}
# === ORGAN_EMAIL_OTP_END ===
