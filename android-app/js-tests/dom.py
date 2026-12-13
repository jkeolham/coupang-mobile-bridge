"""아주 작은 HTML → 트리 변환기 (테스트용)."""
import json
from html.parser import HTMLParser

VOID = {'br', 'img', 'meta', 'input', 'hr', 'link', 'source', 'area', 'base', 'col', 'embed', 'param', 'track', 'wbr'}


class _Parser(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.root = {'t': 'html', 'a': {}, 'c': []}
        self.stack = [self.root]
        self.title = ''

    def handle_starttag(self, tag, attrs):
        node = {'t': tag, 'a': {k: (v if v is not None else '') for k, v in attrs}, 'c': []}
        self.stack[-1]['c'].append(node)
        if tag not in VOID:
            self.stack.append(node)

    def handle_startendtag(self, tag, attrs):
        node = {'t': tag, 'a': {k: (v if v is not None else '') for k, v in attrs}, 'c': []}
        self.stack[-1]['c'].append(node)

    def handle_endtag(self, tag):
        for i in range(len(self.stack) - 1, 0, -1):
            if self.stack[i]['t'] == tag:
                del self.stack[i:]
                break

    def handle_data(self, data):
        if not data:
            return
        text = data
        if self.stack[-1]['t'] == 'title':
            self.title += text.strip()
        self.stack[-1]['c'].append({'x': text})


def parse(html):
    p = _Parser()
    p.feed(html)
    return {'tree': p.root, 'title': p.title}


if __name__ == '__main__':
    print(json.dumps(parse('<div class="a">x<span>1</span></div>'), ensure_ascii=False))
