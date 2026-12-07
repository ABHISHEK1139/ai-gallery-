"""Stable source entry point; application code lives in ai_gallery_pc/."""
import runpy
import sys

if __name__ == "__main__":
    if getattr(sys, "frozen", False):
        from ai_gallery_pc.server import main
        main()
    else:
        # Execute bootstrap before importing third-party server dependencies.
        runpy.run_module("ai_gallery_pc.server", run_name="__main__")
