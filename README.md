<h1 align="center">🎬 Hindi Video Clipper</h1>

<p align="center"><em>A Java pipeline that turns long Hindi videos into short, self-contained MP4 clips.</em></p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-17%2B-007396?logo=openjdk&logoColor=white" alt="Java 17+" />
  <img src="https://img.shields.io/badge/Build-Maven-C71A36?logo=apachemaven&logoColor=white" alt="Maven" />
  <img src="https://img.shields.io/badge/Video-FFmpeg-007808?logo=ffmpeg&logoColor=white" alt="FFmpeg" />
  <img src="https://img.shields.io/badge/Transcription-Groq%20Whisper-F55036" alt="Groq Whisper" />
  <img src="https://img.shields.io/badge/Clip%20Selection-Claude-D97757" alt="Claude" />
</p>

---

## 📝 Description

Hindi Video Clipper takes a long Hindi video and produces short MP4 clips that make sense on their own. It transcribes the audio with Whisper on Groq, lets Claude (on the free claude.ai chat) choose the segments that form complete thoughts, and cuts them with FFmpeg. No paid API is required.

---

## 📖 Table of Contents

- [Description](#-description)
- [Features](#-features)
- [How It Works](#-how-it-works)
- [Project Structure](#-project-structure)
- [Prerequisites](#-prerequisites)
- [Setup and Installation](#-setup-and-installation)
- [Running the Application](#-running-the-application)
- [Configuration](#-configuration)
- [Troubleshooting](#-troubleshooting)
- [Limitations](#-limitations)
- [Future Enhancements](#-future-enhancements)
- [Security](#-security)
- [License](#-license)

---

## ✨ Features

- Hindi transcription using Whisper large-v3 on Groq
- Audio is split into 20-minute pieces and the timestamps are merged back together, so long videos don't hit upload limits
- Automatic retry on temporary API errors (502, 503, 429), with per-piece caching so a failed run resumes where it stopped
- Clip selection by Claude using rules for self-contained clips (complete thoughts, no reliance on earlier context or visuals)
- Validation of clip length and score, and removal of overlapping clips
- H.264/AAC MP4 output that plays on phones, browsers and social platforms
- Free to run: Groq's free tier plus the free claude.ai chat

---

## 🔄 How It Works

```
video.mp4
   │  FFmpeg: extract and split audio
   ▼
audio parts ──► Groq Whisper (Hindi) ──► transcript.json
                                              │
                               for_claude_partN.txt   (generated prompt + numbered transcript)
                                              │
                          you paste into claude.ai ──► clips_N.json (saved by you)
                                              │
                          validate, filter, de-overlap
                                              │
                                  FFmpeg ──► clips/clip_XX.mp4
```

The program runs in two phases using the same command. **Phase 1** transcribes the video and writes the prompt files. **Phase 2** runs once you have saved Claude's replies, and cuts the clips. It decides which phase to run by checking whether any `clips*.json` files exist.

---

## 📁 Project Structure

```
.
├── pom.xml
└── src/main/java/com/example/ClipMaker.java
```

Files generated at runtime (keep them out of version control): `audio.mp3`, `audio_part_*.mp3`, `transcript*.json`, `for_claude_part*.txt`, `clips*.json` and the `clips/` folder.

---

## 📋 Prerequisites

- Java 17 or newer (the project compiles with `maven.compiler.release` set to 17, so newer JDKs also work)
- Maven, or an IDE with Maven support such as VS Code with the Extension Pack for Java
- [FFmpeg](https://ffmpeg.org/) available on your PATH
- A free [Groq](https://console.groq.com) API key
- A [claude.ai](https://claude.ai) account (the free plan works)

---

## 📦 Setup and Installation

1. Clone the repository and open the folder that contains `pom.xml`.
2. Check your tools:
   ```
   java -version
   ffmpeg -version
   ```
3. Set `JAVA_HOME` to your JDK folder if Maven reports it as missing.
4. Set your Groq key as an environment variable:
   - Windows (PowerShell): `$env:GROQ_API_KEY="your_key"`
   - macOS / Linux: `export GROQ_API_KEY=your_key`

   In VS Code you can instead add it to `.vscode/launch.json` (do not commit this file):
   ```json
   {
     "version": "0.2.0",
     "configurations": [{
       "type": "java",
       "name": "ClipMaker",
       "request": "launch",
       "mainClass": "com.example.ClipMaker",
       "cwd": "${workspaceFolder}",
       "env": { "GROQ_API_KEY": "your_key" }
     }]
   }
   ```

---

## 🚀 Running the Application

### 1. Transcribe

Put your video in the project folder as `video.mp4` (or pass another path as the first argument), then run:

```
mvn compile exec:java
```

or press Run / F5 in VS Code. When it finishes you will have `transcript.json` and one or more `for_claude_partN.txt` files.

### 2. Pick clips with Claude

For each `for_claude_partN.txt`:

1. Open the file, select all, and copy.
2. Paste it into a new chat on claude.ai and send. The prompt is already included in the file.
3. Copy Claude's JSON reply and save it in the project folder as `clips_N.json`, matching the part number.

Use a separate chat for each part. If a paste is rejected as too long, lower `PART_SIZE` in `ClipMaker.java`, delete the `for_claude_part*.txt` files, and run again.

### 3. Cut the clips

Run the same command again. The program finds the `clips*.json` files, filters them, and writes MP4 files into the `clips/` folder.

### Processing another video

Delete the working files so the old transcript isn't reused, and move the old `clips/` folder first:

```
Remove-Item audio.mp3, audio_part_*.mp3, transcript.json, transcript_chunk_*.json, for_claude_part*.txt, clips*.json -ErrorAction SilentlyContinue
Rename-Item clips video1_clips
```

Then repeat the three steps above.

---

## 🔧 Configuration

Constants at the top of `ClipMaker.java`:

| Constant | Default | Meaning |
|---|---|---|
| `AUDIO_CHUNK_SEC` | 1200 | Length of each audio piece sent to Groq |
| `PART_SIZE` | 400 | Transcript segments per file pasted into claude.ai |
| `MIN_SCORE` | 7 | Minimum score (1 to 10) for a clip to be kept |
| `MIN_SEC` / `MAX_SEC` | 25 / 130 | Allowed clip length in seconds |
| `PAD` | 0.3 | Seconds of padding added around each clip |

Video quality is set in `cutClips` (`-crf 20`, `-preset veryfast`). A lower CRF gives higher quality and larger files.

---

## 🐛 Troubleshooting

| Problem | Fix |
|---|---|
| `JAVA_HOME not found` | Set `JAVA_HOME` to your JDK folder and restart the terminal or IDE |
| `package com.fasterxml.jackson... does not exist` | Run through Maven or the Java extension, not a plain `javac` runner such as Code Runner |
| `Video not found` | Name the file `video.mp4` or pass its path as an argument |
| `Groq error 401` | The API key is wrong or has stray spaces |
| `Groq error 502/503/429` | Temporary. The program retries automatically. Rerun if it still fails |
| `no JSON array found` in a `clips` file | The file is empty or the paste failed. Save Claude's reply again |
| Fewer clips than expected | Lower `MIN_SCORE` or check the length filters |
| Clip starts or ends mid-sentence | Adjust `startIdx` or `endIdx` in the `clips_N.json` file by one or two and rerun |

---

## 🚧 Limitations

- Clip choice depends on transcript quality. Spot-check `transcript.json` for Hindi accuracy before trusting the selection.
- Claude only sees text, so a clip that depends on something shown on screen may not make sense alone.
- Clips that span two transcript parts can be missed, because each part is judged separately.
- Audio piece boundaries can slightly distort a sentence at the join.
- Treat the output as a first draft and watch the clips before publishing.

---

## 🔮 Future Enhancements

- Burned-in Hindi subtitles using a Devanagari font
- Vertical 9:16 export for Shorts and Reels
- Optional fully automatic mode using an LLM API instead of the copy-paste step
- Parallel clip cutting for faster output
- Simple GUI or command-line options for the tuning constants

---

## 🔒 Security

Never commit API keys. Add this to your `.gitignore`:

```
.vscode/launch.json
target/
audio*.mp3
transcript*.json
for_claude_part*.txt
clips*.json
clips/
*.mp4
```

If a key is exposed, delete it in the provider's dashboard and create a new one.

---

## 📄 License

Add a license of your choice (for example MIT) before publishing.
