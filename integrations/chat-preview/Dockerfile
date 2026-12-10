# syntax=docker/dockerfile:1
FROM ghcr.io/ggml-org/llama.cpp:server@sha256:e8da32ac2b1806db0afa27c50874d474cd8576437e452da17173991540b4dd41 AS server
ENV LLAMA_ARG_CTX_SIZE=8192 LLAMA_ARG_N_PARALLEL=2 LLAMA_ARG_THREADS=4

FROM server AS qwen3-1.7b
ADD --checksum=sha256:e0801cbda7e2f3fd00bea4d73b53b422b14b13aa130e778f6414b6b641920b7e \
    https://huggingface.co/lmstudio-community/Qwen3-1.7B-GGUF/resolve/97628ceb7c121b629a2a9392eb9b97bd4c2a8f66/Qwen3-1.7B-Q4_K_M.gguf \
    /models/model.gguf
ENV LLAMA_ARG_N_PARALLEL=1
CMD ["-m", "/models/model.gguf", "--alias", "qwen3-1.7b", "--jinja", "--chat-template-kwargs", "{\"enable_thinking\":false}", "--metrics"]

FROM server AS qwen3-0.6b
ADD --checksum=sha256:cd47557a67d7e8f2891d98b5e1dbf2988544569fdf4f1bdb30e92b71aa61b548 \
    https://huggingface.co/lmstudio-community/Qwen3-0.6B-GGUF/resolve/3334d820ab76652cf6e242d7c6302b10f0951f23/Qwen3-0.6B-Q4_K_M.gguf \
    /models/model.gguf

CMD ["-m", "/models/model.gguf", "--alias", "qwen3-0.6b", "--jinja", "--chat-template-kwargs", "{\"enable_thinking\":false}", "--metrics"]
