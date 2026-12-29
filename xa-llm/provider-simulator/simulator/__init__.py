"""Local, synthetic Messages and video provider. Python standard library only."""


class Problem(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status, self.code = status, code
