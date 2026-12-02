#!/bin/bash
v="$1"; n="$2"; mkdir -p "$n"
ffmpeg -v error -y -i "$v" -vf "fps=2" -q:v 2 "$n/f_%04d.jpg"
echo "$n frames: $(ls $n/*.jpg | wc -l)"
